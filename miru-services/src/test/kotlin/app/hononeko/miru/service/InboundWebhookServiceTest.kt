package app.hononeko.miru.service

import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.leadership.MutableLeadershipState
import app.hononeko.miru.persistence.model.InboundWebhookEndpointRecord
import app.hononeko.miru.persistence.model.InboundWebhookReceiptFilter
import app.hononeko.miru.persistence.model.InboundWebhookReceiptPage
import app.hononeko.miru.persistence.model.InboundWebhookReceiptRecord
import app.hononeko.miru.persistence.model.InboundWebhookReceiptStatus
import app.hononeko.miru.persistence.repository.InboundWebhookRepository
import app.hononeko.miru.webhook.inbound.InboundTriggerSink
import app.hononeko.miru.webhook.inbound.InboundWebhookAuthMode
import app.hononeko.miru.webhook.inbound.InboundWebhookClassification
import app.hononeko.miru.webhook.inbound.InboundWebhookClassifier
import app.hononeko.miru.webhook.inbound.InboundWebhookHeaders
import app.hononeko.miru.webhook.inbound.InboundWebhookHmacScheme
import app.hononeko.miru.webhook.inbound.InboundWebhookMetricsListener
import app.hononeko.miru.webhook.inbound.InboundWebhookRequestOutcome
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import app.hononeko.miru.webhook.inbound.InboundWebhookTrigger
import app.hononeko.miru.webhook.inbound.TriggerRelayBus
import app.hononeko.miru.webhook.inbound.TriggerSubmissionResult
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.HexFormat
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private class InMemoryInboundWebhookRepository : InboundWebhookRepository {
    val rows = LinkedHashMap<String, InboundWebhookEndpointRecord>()
    val failFindById = AtomicBoolean(false)
    val failReceiptWrites = AtomicBoolean(false)
    val unconditionalCalls = CopyOnWriteArrayList<Triple<String, Long, String?>>()
    val monotonicCalls = CopyOnWriteArrayList<Triple<String, Long, String?>>()
    val receiptLog = CopyOnWriteArrayList<InboundWebhookReceiptRecord>()

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<InboundWebhookEndpointRecord>> =
        rows.values.toList().right()

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, InboundWebhookEndpointRecord?> =
        if (failFindById.get()) {
            MiruError.PersistenceError("findById", "db down").left()
        } else {
            rows[id].right()
        }

    override suspend fun findBySource(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, List<InboundWebhookEndpointRecord>> =
        rows.values.filter { it.sourceType == sourceType && it.sourceInstanceId == sourceInstanceId }.right()

    override suspend fun insert(
        record: InboundWebhookEndpointRecord,
    ): Either<MiruError.PersistenceError, InboundWebhookEndpointRecord> {
        rows[record.id] = record
        return record.right()
    }

    override suspend fun update(record: InboundWebhookEndpointRecord): Either<MiruError.PersistenceError, Boolean> {
        if (record.id !in rows) return false.right()
        val existing = rows.getValue(record.id)
        rows[record.id] =
            existing.copy(
                name = record.name,
                classifierKey = record.classifierKey,
                sourceType = record.sourceType,
                sourceInstanceId = record.sourceInstanceId,
                allowedTopics = record.allowedTopics,
                authHeaderName = record.authHeaderName,
                enabled = record.enabled,
                updatedAtMs = record.updatedAtMs,
            )
        return true.right()
    }

    override suspend fun updateWithSecret(
        record: InboundWebhookEndpointRecord,
    ): Either<MiruError.PersistenceError, InboundWebhookEndpointRecord?> {
        if (record.id !in rows) return null.right()
        val existing = rows.getValue(record.id)
        val updated =
            existing.copy(
                name = record.name,
                classifierKey = record.classifierKey,
                sourceType = record.sourceType,
                sourceInstanceId = record.sourceInstanceId,
                allowedTopics = record.allowedTopics,
                hmacScheme = record.hmacScheme,
                authHeaderName = record.authHeaderName,
                secretHash = record.secretHash,
                encryptedSecret = record.encryptedSecret,
                secretPrefix = record.secretPrefix,
                externalWebhookId = record.externalWebhookId,
                receiverBaseUrl = record.receiverBaseUrl,
                enabled = record.enabled,
                updatedAtMs = record.updatedAtMs,
            )
        rows[record.id] = updated
        return updated.right()
    }

    override suspend fun rotateSecret(
        id: String,
        secretHash: String?,
        encryptedSecret: String?,
        secretPrefix: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, InboundWebhookEndpointRecord?> {
        val existing = rows[id] ?: return null.right()
        val updated =
            existing.copy(
                secretHash = secretHash,
                encryptedSecret = encryptedSecret,
                secretPrefix = secretPrefix,
                updatedAtMs = updatedAtMs,
            )
        rows[id] = updated
        return updated.right()
    }

    override suspend fun recordReceiptUnconditional(
        id: String,
        receivedAtMs: Long,
        eventLabel: String?,
    ): Either<MiruError.PersistenceError, Boolean> {
        unconditionalCalls += Triple(id, receivedAtMs, eventLabel)
        if (failReceiptWrites.get()) return MiruError.PersistenceError("receipt", "db busy").left()
        val existing = rows[id] ?: return false.right()
        rows[id] = existing.copy(lastReceivedAtMs = receivedAtMs, lastEventLabel = eventLabel)
        return true.right()
    }

    override suspend fun recordReceiptMonotonic(
        id: String,
        receivedAtMs: Long,
        eventLabel: String?,
    ): Either<MiruError.PersistenceError, Boolean> {
        monotonicCalls += Triple(id, receivedAtMs, eventLabel)
        if (failReceiptWrites.get()) return MiruError.PersistenceError("receipt", "db busy").left()
        val existing = rows[id] ?: return false.right()
        val prev = existing.lastReceivedAtMs
        if (prev != null && prev >= receivedAtMs) return false.right()
        rows[id] = existing.copy(lastReceivedAtMs = receivedAtMs, lastEventLabel = eventLabel)
        return true.right()
    }

    override suspend fun insertReceipt(
        record: InboundWebhookReceiptRecord,
        maxRetainedRows: Int,
    ): Either<MiruError.PersistenceError, Int> {
        if (failReceiptWrites.get()) return MiruError.PersistenceError("receipt_log", "db busy").left()
        receiptLog += record
        var pruned = 0
        while (receiptLog.size > maxRetainedRows.coerceAtLeast(0)) {
            receiptLog.removeAt(0)
            pruned++
        }
        return pruned.right()
    }

    override suspend fun queryReceipts(
        filter: InboundWebhookReceiptFilter,
    ): Either<MiruError.PersistenceError, InboundWebhookReceiptPage> {
        val filtered =
            receiptLog
                .asSequence()
                .filter { filter.endpointId == null || it.endpointId == filter.endpointId }
                .filter { filter.status == null || it.status == filter.status }
                .sortedWith(compareByDescending<InboundWebhookReceiptRecord> { it.receivedAtMs }.thenByDescending { it.id })
                .toList()
        val safeLimit = filter.limit.coerceIn(0, InboundWebhookReceiptFilter.MAX_LIMIT)
        val safeOffset = filter.offset.coerceAtLeast(0)
        val page = filtered.drop(safeOffset).take(safeLimit)
        return InboundWebhookReceiptPage(
            items = page,
            totalCount = filtered.size.toLong(),
            limit = safeLimit,
            offset = safeOffset,
        ).right()
    }

    override suspend fun deleteById(id: String): Either<MiruError.PersistenceError, Boolean> {
        val removed = rows.remove(id) != null
        if (removed) {
            receiptLog.removeIf { it.endpointId == id }
        }
        return removed.right()
    }

    override suspend fun deleteBySource(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, Int> {
        val toRemove = rows.values.filter { it.sourceType == sourceType && it.sourceInstanceId == sourceInstanceId }.map { it.id }
        toRemove.forEach(rows::remove)
        return toRemove.size.right()
    }
}

private fun signRawBody(
    secret: String,
    timestampSec: Long,
    rawBody: ByteArray,
): String {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
    mac.update("$timestampSec.".toByteArray(Charsets.US_ASCII))
    val digest = mac.doFinal(rawBody)
    return "sha256=${HexFormat.of().formatHex(digest)}"
}

class InboundWebhookServiceTest :
    FunSpec({
        val admin = MiruPrincipal(accountId = "acc-admin", username = "admin", role = MiruRole.ADMIN)
        val viewer = MiruPrincipal(accountId = "acc-user", username = "viewer", role = MiruRole.USER)

        test("manages CRUD, secret generation/rotation, reserved header blocklist, and optional MIRU_ENCRYPTION_KEY parity") {
            val repo = InMemoryInboundWebhookRepository()
            val nowMs = AtomicLong(1_700_000_000_000L)
            val serviceWithoutKey =
                InboundWebhookService(
                    repository = repo,
                    triggerSink = InboundTriggerSink { TriggerSubmissionResult.ACCEPTED },
                    encryptionKey = null,
                    clock = { nowMs.get() },
                )

            // Non-admin rejected with 403
            serviceWithoutKey.listEndpoints(viewer).shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()

            // Empty list surfaces encryptionKeyConfigured = false
            serviceWithoutKey.listEndpoints(admin).shouldBeRight().let { list ->
                list.endpoints shouldBe emptyList()
                list.encryptionKeyConfigured shouldBe false
                list.availableClassifiers shouldContainExactly listOf("generic")
            }

            // BEARER_TOKEN & HEADER_TOKEN work without MIRU_ENCRYPTION_KEY
            val createdBearer =
                serviceWithoutKey
                    .createEndpoint(
                        admin,
                        CreateInboundWebhookCommand(
                            name = "Seerr Bearer",
                            allowedTopics = listOf(InboundWebhookTopic.MEDIA_REQUESTS),
                            authMode = InboundWebhookAuthMode.BEARER_TOKEN,
                        ),
                    ).shouldBeRight()
            createdBearer.secret shouldStartWith "miru_wh_"
            createdBearer.endpoint.secretPrefix shouldBe createdBearer.secret.take(12)
            createdBearer.endpoint.receiverPath shouldBe "/api/v1/webhooks/inbound/${createdBearer.endpoint.id}"
            createdBearer.toString() shouldNotContain createdBearer.secret

            val createdHeader =
                serviceWithoutKey
                    .createEndpoint(
                        admin,
                        CreateInboundWebhookCommand(
                            name = "Custom Header",
                            allowedTopics = listOf(InboundWebhookTopic.REPORTED_ISSUES),
                            authMode = InboundWebhookAuthMode.HEADER_TOKEN,
                            authHeaderName = "X-Seerr-Token",
                        ),
                    ).shouldBeRight()
            createdHeader.endpoint.authHeaderName shouldBe "x-seerr-token"

            // HMAC_SHA256 fails closed without MIRU_ENCRYPTION_KEY
            serviceWithoutKey
                .createEndpoint(
                    admin,
                    CreateInboundWebhookCommand(
                        name = "HMAC Denied",
                        allowedTopics = listOf(InboundWebhookTopic.MEDIA_REQUESTS),
                        authMode = InboundWebhookAuthMode.HMAC_SHA256,
                    ),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()

            // Reserved headers and invalid source bindings are rejected
            for (reserved in listOf("Authorization", "Cookie", "X-Api-Key", "X-Forwarded-For", "X-Miru-Custom", "Host")) {
                serviceWithoutKey
                    .createEndpoint(
                        admin,
                        CreateInboundWebhookCommand(
                            name = "Bad Header",
                            allowedTopics = listOf(InboundWebhookTopic.MEDIA_REQUESTS),
                            authMode = InboundWebhookAuthMode.HEADER_TOKEN,
                            authHeaderName = reserved,
                        ),
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
            }
            serviceWithoutKey
                .createEndpoint(
                    admin,
                    CreateInboundWebhookCommand(
                        name = "Half Bound",
                        sourceType = "seerr",
                        sourceInstanceId = null,
                        allowedTopics = listOf(InboundWebhookTopic.MEDIA_REQUESTS),
                        authMode = InboundWebhookAuthMode.BEARER_TOKEN,
                    ),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()

            // PATCH updates name/enabled and rejects authHeaderName on bearer endpoint
            serviceWithoutKey
                .updateEndpoint(admin, createdBearer.endpoint.id, UpdateInboundWebhookCommand(authHeaderName = "x-tok"))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()

            val patched =
                serviceWithoutKey
                    .updateEndpoint(
                        admin,
                        createdHeader.endpoint.id,
                        UpdateInboundWebhookCommand(name = "Renamed Header", authHeaderName = "X-New-Token", enabled = false),
                    ).shouldBeRight()
            patched.name shouldBe "Renamed Header"
            patched.authHeaderName shouldBe "x-new-token"
            patched.enabled shouldBe false

            // Rotate secret produces a new secret and redacts toString()
            val rotated = serviceWithoutKey.rotateSecret(admin, createdBearer.endpoint.id).shouldBeRight()
            rotated.secret shouldStartWith "miru_wh_"
            (rotated.secret != createdBearer.secret) shouldBe true
            rotated.toString() shouldNotContain rotated.secret

            // Delete removes endpoint; second delete returns 404
            serviceWithoutKey.deleteEndpoint(admin, createdHeader.endpoint.id).shouldBeRight()
            serviceWithoutKey.deleteEndpoint(admin, createdHeader.endpoint.id).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.NotFound>()
        }

        test("verifies BEARER_TOKEN, HEADER_TOKEN, raw-byte HMAC_SHA256, duplicate headers, replay window, and decrypt errors") {
            val repo = InMemoryInboundWebhookRepository()
            val encryptionKey = TestCredentials.encryptionKey(seed = "inbound-hmac-service")
            val nowMs = AtomicLong(1_798_550_000_000L)
            val metricsEvents = CopyOnWriteArrayList<Pair<String, InboundWebhookRequestOutcome>>()
            val metrics =
                object : InboundWebhookMetricsListener {
                    override fun onRequest(
                        classifier: String,
                        outcome: InboundWebhookRequestOutcome,
                    ) {
                        metricsEvents += classifier to outcome
                    }
                }
            val service =
                InboundWebhookService(
                    repository = repo,
                    triggerSink = InboundTriggerSink { TriggerSubmissionResult.ACCEPTED },
                    encryptionKey = encryptionKey,
                    metricsListener = metrics,
                    clock = { nowMs.get() },
                )

            val bearer =
                service
                    .createEndpoint(
                        admin,
                        CreateInboundWebhookCommand(
                            name = "Bearer",
                            allowedTopics = listOf(InboundWebhookTopic.MEDIA_REQUESTS),
                            authMode = InboundWebhookAuthMode.BEARER_TOKEN,
                        ),
                    ).shouldBeRight()
            val header =
                service
                    .createEndpoint(
                        admin,
                        CreateInboundWebhookCommand(
                            name = "Header",
                            allowedTopics = listOf(InboundWebhookTopic.MEDIA_REQUESTS),
                            authMode = InboundWebhookAuthMode.HEADER_TOKEN,
                            authHeaderName = "x-hook-token",
                        ),
                    ).shouldBeRight()
            val hmac =
                service
                    .createEndpoint(
                        admin,
                        CreateInboundWebhookCommand(
                            name = "HMAC",
                            allowedTopics = listOf(InboundWebhookTopic.MEDIA_REQUESTS),
                            authMode = InboundWebhookAuthMode.HMAC_SHA256,
                        ),
                    ).shouldBeRight()

            // Valid Bearer (case-insensitive scheme), Header, and raw non-UTF-8 binary body HMAC
            service.authenticate(bearer.endpoint.id, mapOf("Authorization" to listOf("bearer ${bearer.secret}")), ByteArray(0))
                .shouldBeRight()
            service.authenticate(header.endpoint.id, mapOf("X-Hook-Token" to listOf(header.secret)), ByteArray(0))
                .shouldBeRight()

            val nonUtf8Bytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x80.toByte(), 0x42)
            val tsSec = nowMs.get() / 1_000L
            val validSig = signRawBody(hmac.secret, tsSec, nonUtf8Bytes)
            service
                .authenticate(
                    hmac.endpoint.id,
                    mapOf("X-Miru-Timestamp" to listOf(tsSec.toString()), "X-Miru-Signature-256" to listOf(validSig)),
                    nonUtf8Bytes,
                ).shouldBeRight()

            // Duplicate auth / timestamp / signature headers fail uniformly with 401
            service
                .authenticate(
                    bearer.endpoint.id,
                    mapOf("Authorization" to listOf("Bearer ${bearer.secret}", "Bearer other")),
                    ByteArray(0),
                ).shouldBeLeft()
                .let { it.shouldBeInstanceOf<MiruError.Unauthorized>().message shouldBe "Invalid webhook credentials" }
            service
                .authenticate(
                    hmac.endpoint.id,
                    mapOf(
                        "X-Miru-Timestamp" to listOf(tsSec.toString(), tsSec.toString()),
                        "X-Miru-Signature-256" to listOf(validSig),
                    ),
                    nonUtf8Bytes,
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Unauthorized>()

            // Replay timestamp outside ±300s rejected
            val staleTs = tsSec - 301L
            service
                .authenticate(
                    hmac.endpoint.id,
                    mapOf(
                        "X-Miru-Timestamp" to listOf(staleTs.toString()),
                        "X-Miru-Signature-256" to listOf(signRawBody(hmac.secret, staleTs, nonUtf8Bytes)),
                    ),
                    nonUtf8Bytes,
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Unauthorized>()

            // Malformed UUID, unknown UUID, disabled endpoint -> uniform 401
            service.authenticate("not-a-uuid", emptyMap(), ByteArray(0)).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Unauthorized>()
            service.authenticate("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa", emptyMap(), ByteArray(0)).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Unauthorized>()
            service.updateEndpoint(admin, bearer.endpoint.id, UpdateInboundWebhookCommand(enabled = false)).shouldBeRight()
            service.authenticate(bearer.endpoint.id, mapOf("Authorization" to listOf("Bearer ${bearer.secret}")), ByteArray(0))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Unauthorized>()

            // Removed MIRU_ENCRYPTION_KEY on HMAC endpoint -> uniform 401 + DECRYPT_ERROR metric
            val serviceKeyRemoved =
                InboundWebhookService(
                    repository = repo,
                    triggerSink = InboundTriggerSink { TriggerSubmissionResult.ACCEPTED },
                    encryptionKey = null,
                    metricsListener = metrics,
                    clock = { nowMs.get() },
                )
            serviceKeyRemoved
                .authenticate(
                    hmac.endpoint.id,
                    mapOf("X-Miru-Timestamp" to listOf(tsSec.toString()), "X-Miru-Signature-256" to listOf(validSig)),
                    nonUtf8Bytes,
                ).shouldBeLeft()
                .let { it.shouldBeInstanceOf<MiruError.Unauthorized>().message shouldBe "Invalid webhook credentials" }
            metricsEvents.any { it == ("generic" to InboundWebhookRequestOutcome.DECRYPT_ERROR) } shouldBe true

            // DB failure during lookup -> 503 ServiceUnavailable
            repo.failFindById.set(true)
            service.authenticate(hmac.endpoint.id, emptyMap(), ByteArray(0)).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ServiceUnavailable>()
        }

        test("strips secrets before classification, intersects allowedTopics, throttles receipts, and relays on followers") {
            val repo = InMemoryInboundWebhookRepository()
            val nowMs = AtomicLong(1_798_550_000_000L)
            val leadership = MutableLeadershipState(initialLeader = true)
            val submittedLocal = CopyOnWriteArrayList<InboundWebhookTrigger>()
            val publishedRelay = CopyOnWriteArrayList<InboundWebhookTrigger>()
            val failRelay = AtomicBoolean(false)
            val observedHeaders = CopyOnWriteArrayList<InboundWebhookHeaders>()
            val metricsEvents = CopyOnWriteArrayList<Pair<String, InboundWebhookRequestOutcome>>()

            val customClassifier =
                object : InboundWebhookClassifier {
                    override val classifierKey: String = "custom"

                    override fun classify(
                        headers: InboundWebhookHeaders,
                        rawBody: ByteArray,
                    ): InboundWebhookClassification {
                        observedHeaders += headers
                        return when (headers.first("x-test-mode")) {
                            "ping" -> InboundWebhookClassification.TestPing("custom_ping")
                            "ignore" -> InboundWebhookClassification.Ignore("custom_ignore")
                            "escalate" ->
                                InboundWebhookClassification.Trigger(
                                    topics = setOf(InboundWebhookTopic.MEDIA_REQUESTS, InboundWebhookTopic.REPORTED_ISSUES),
                                    eventLabel = "escalate",
                                )
                            "out-of-scope" ->
                                InboundWebhookClassification.Trigger(
                                    topics = setOf(InboundWebhookTopic.REPORTED_ISSUES),
                                    eventLabel = "denied",
                                )
                            "boom" -> error("classifier crashed")
                            else -> InboundWebhookClassification.FallbackAll("fallback")
                        }
                    }
                }

            val fakeRelay =
                object : TriggerRelayBus {
                    override suspend fun publish(trigger: InboundWebhookTrigger): Either<MiruError, Unit> =
                        if (failRelay.get()) {
                            MiruError.ServiceUnavailable("pg down").left()
                        } else {
                            publishedRelay += trigger
                            Unit.right()
                        }

                    override fun addTriggerListener(listener: (InboundWebhookTrigger) -> Unit): () -> Unit = {}
                }

            val sinkMode = AtomicReference(TriggerSubmissionResult.ACCEPTED)
            val service =
                InboundWebhookService(
                    repository = repo,
                    triggerSink =
                        InboundTriggerSink { trigger ->
                            when (val mode = sinkMode.get()) {
                                TriggerSubmissionResult.ACCEPTED -> {
                                    submittedLocal.add(trigger)
                                    TriggerSubmissionResult.ACCEPTED
                                }
                                else -> mode
                            }
                        },
                    triggerRelayBus = fakeRelay,
                    leadershipState = leadership,
                    classifiers = listOf(GenericInboundWebhookClassifier(), customClassifier),
                    metricsListener =
                        object : InboundWebhookMetricsListener {
                            override fun onRequest(
                                classifier: String,
                                outcome: InboundWebhookRequestOutcome,
                            ) {
                                metricsEvents += classifier to outcome
                            }
                        },
                    clock = { nowMs.get() },
                )

            val created =
                service
                    .createEndpoint(
                        admin,
                        CreateInboundWebhookCommand(
                            name = "Scoped Custom",
                            classifierKey = "custom",
                            sourceType = "seerr",
                            sourceInstanceId = "default",
                            allowedTopics = listOf(InboundWebhookTopic.MEDIA_REQUESTS),
                            authMode = InboundWebhookAuthMode.HEADER_TOKEN,
                            authHeaderName = "x-secret-hdr",
                        ),
                    ).shouldBeRight()

            suspend fun deliver(mode: String?): Either<MiruError, InboundWebhookProcessResult> {
                val decoyBearer = TestCredentials.webhookSecret(seed = "svc-decoy-bearer")
                val decoyCookie = TestCredentials.token(prefix = "sess", seed = "svc-decoy-cookie")
                val headers =
                    buildMap {
                        put("X-Secret-Hdr", listOf(created.secret))
                        put("Authorization", listOf("Bearer $decoyBearer"))
                        put("Cookie", listOf("miru_session=$decoyCookie"))
                        if (mode != null) put("X-Test-Mode", listOf(mode))
                    }
                val verified = service.authenticate(created.endpoint.id, headers, ByteArray(0)).shouldBeRight()
                return service.processVerified(verified)
            }

            // 1. Escalating classifier is clamped strictly to endpoint.allowedTopics (MEDIA_REQUESTS only)
            val escalated = deliver("escalate").shouldBeRight()
            escalated.outcome shouldBe InboundWebhookReceiptOutcome.ACCEPTED
            escalated.topics shouldContainExactly listOf(InboundWebhookTopic.MEDIA_REQUESTS)
            escalated.relayed shouldBe false
            submittedLocal.map { it.topic } shouldContainExactly listOf(InboundWebhookTopic.MEDIA_REQUESTS)
            // Secret headers stripped before classifier saw them
            observedHeaders.last().first("x-secret-hdr").shouldBeNull()
            observedHeaders.last().first("authorization").shouldBeNull()
            observedHeaders.last().first("cookie").shouldBeNull()
            repo.monotonicCalls.size shouldBe 1

            // 2. Second delivery within 30s does NOT trigger extra receipt DB write
            nowMs.addAndGet(5_000L)
            deliver("escalate").shouldBeRight()
            repo.monotonicCalls.size shouldBe 1

            // 3. Out-of-scope topic intersection -> IGNORED, zero triggers submitted
            val countBefore = submittedLocal.size
            deliver("out-of-scope").shouldBeRight().outcome shouldBe InboundWebhookReceiptOutcome.IGNORED
            submittedLocal.size shouldBe countBefore

            // 4. TestPing writes unconditionally even within 30s throttle and triggers zero syncs
            deliver("ping").shouldBeRight().outcome shouldBe InboundWebhookReceiptOutcome.TEST_PING
            repo.unconditionalCalls.size shouldBe 1
            submittedLocal.size shouldBe countBefore

            // 5. Throwing classifier degrades safely to FallbackAll
            deliver("boom").shouldBeRight().outcome shouldBe InboundWebhookReceiptOutcome.ACCEPTED
            submittedLocal.size shouldBe countBefore + 1

            // 6. Follower relays over TriggerRelayBus (202 Accepted) and fails with 503 if PG publish fails
            leadership.setLeader(false)
            nowMs.addAndGet(35_000L)
            val relayed = deliver("escalate").shouldBeRight()
            relayed.relayed shouldBe true
            publishedRelay.size shouldBe 1
            repo.monotonicCalls.size shouldBe 2

            failRelay.set(true)
            deliver("escalate").shouldBeLeft().shouldBeInstanceOf<MiruError.ServiceUnavailable>()
            metricsEvents.any { it == ("custom" to InboundWebhookRequestOutcome.RELAY_FAILED) } shouldBe true

            // 7. Leader with stopped coordinator (NOT_RUNNING) returns 503 instead of silently dropping with 202;
            //    NO_HANDLER (feature disabled) returns IGNORED (HTTP 202 without retry-storming or false ACCEPTED receipt)
            leadership.setLeader(true)
            val receiptsBeforeNotRunning = repo.monotonicCalls.size
            val acceptedCountBefore = metricsEvents.count { it.second == InboundWebhookRequestOutcome.ACCEPTED }
            nowMs.addAndGet(35_000L)
            sinkMode.set(TriggerSubmissionResult.NOT_RUNNING)
            deliver("escalate").shouldBeLeft().shouldBeInstanceOf<MiruError.ServiceUnavailable>()
            repo.monotonicCalls.size shouldBe receiptsBeforeNotRunning
            metricsEvents.count { it.second == InboundWebhookRequestOutcome.ACCEPTED } shouldBe acceptedCountBefore

            sinkMode.set(TriggerSubmissionResult.NO_HANDLER)
            deliver("escalate").shouldBeRight().outcome shouldBe InboundWebhookReceiptOutcome.IGNORED
        }

        test("records secret-free failure and success receipts with failure throttling while ignoring unknown UUIDs") {
            val repo = InMemoryInboundWebhookRepository()
            val nowMs = AtomicLong(1_700_000_000_000L)
            val service =
                InboundWebhookService(
                    repository = repo,
                    triggerSink = InboundTriggerSink { TriggerSubmissionResult.ACCEPTED },
                    encryptionKey = TestCredentials.encryptionKey(seed = "receipt-log"),
                    clock = { nowMs.get() },
                )

            val created =
                service
                    .createEndpoint(
                        admin,
                        CreateInboundWebhookCommand(
                            name = "Seerr Push",
                            allowedTopics = listOf(InboundWebhookTopic.MEDIA_REQUESTS),
                            authMode = InboundWebhookAuthMode.BEARER_TOKEN,
                        ),
                    ).shouldBeRight()

            // Unknown UUID never writes a receipt row
            service.authenticate("99999999-9999-4999-8999-999999999999", emptyMap(), ByteArray(0)).shouldBeLeft()
            service.recordPreAuthEndpointFailure("99999999-9999-4999-8999-999999999999", 413, "payload_too_large", "too big")
            repo.receiptLog.size shouldBe 0

            // Missing Bearer prefix records helpful secret-free diagnostic immediately
            service
                .authenticate(created.endpoint.id, mapOf("Authorization" to listOf(created.secret)), ByteArray(0))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Unauthorized>()
            repo.receiptLog.size shouldBe 1
            repo.receiptLog.last().let { rec ->
                rec.status shouldBe InboundWebhookReceiptStatus.FAILED
                rec.httpStatus shouldBe 401
                rec.outcomeCode shouldBe "invalid_auth_scheme"
                rec.errorMessage.orEmpty() shouldNotContain created.secret
            }

            // Second auth failure within 5s is throttled (no DB spam)
            nowMs.addAndGet(1_000L)
            service.authenticate(created.endpoint.id, emptyMap(), ByteArray(0)).shouldBeLeft()
            repo.receiptLog.size shouldBe 1

            // After 5s window, next failure (e.g. disabled endpoint) is recorded
            nowMs.addAndGet(5_000L)
            service.updateEndpoint(admin, created.endpoint.id, UpdateInboundWebhookCommand(enabled = false)).shouldBeRight()
            service
                .authenticate(created.endpoint.id, mapOf("Authorization" to listOf("Bearer ${created.secret}")), ByteArray(0))
                .shouldBeLeft()
            repo.receiptLog.size shouldBe 2
            repo.receiptLog.last().outcomeCode shouldBe "disabled"

            // Non-admin cannot list receipts
            service.listReceipts(viewer, InboundWebhookReceiptFilter()).shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()
            val listed =
                service
                    .listReceipts(admin, InboundWebhookReceiptFilter(status = InboundWebhookReceiptStatus.FAILED))
                    .shouldBeRight()
            listed.totalCount shouldBe 2L
        }

        test("verifies SILO_V1 X-Silo-Signature HMAC, strips signature header, supports custom secret, and deletes by source") {
            val repo = InMemoryInboundWebhookRepository()
            val encKey = TestCredentials.encryptionKey(seed = "silo-hmac-test")
            val nowMs = AtomicLong(1_700_000_000_000L)
            val submitted = mutableListOf<InboundWebhookTrigger>()
            val observedHeaders = mutableListOf<InboundWebhookHeaders>()
            val spyingSiloClassifier =
                object : InboundWebhookClassifier {
                    private val delegate = SiloInboundWebhookClassifier()
                    override val classifierKey: String = delegate.classifierKey

                    override fun classify(
                        headers: InboundWebhookHeaders,
                        rawBody: ByteArray,
                    ): InboundWebhookClassification {
                        observedHeaders += headers
                        return delegate.classify(headers, rawBody)
                    }
                }
            val service =
                InboundWebhookService(
                    repository = repo,
                    triggerSink =
                        InboundTriggerSink { trigger ->
                            submitted += trigger
                            TriggerSubmissionResult.ACCEPTED
                        },
                    encryptionKey = encKey,
                    classifiers = listOf(GenericInboundWebhookClassifier(), spyingSiloClassifier),
                    clock = { nowMs.get() },
                )

            // Reject invalid hmacScheme/signingSecret combinations on non-HMAC auth modes
            service
                .createEndpoint(
                    admin,
                    CreateInboundWebhookCommand(
                        name = "Bad Scheme",
                        allowedTopics = listOf(InboundWebhookTopic.MEDIA_REQUESTS),
                        authMode = InboundWebhookAuthMode.BEARER_TOKEN,
                        hmacScheme = InboundWebhookHmacScheme.SILO_V1,
                    ),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()

            service
                .createEndpoint(
                    admin,
                    CreateInboundWebhookCommand(
                        name = "Short Secret",
                        allowedTopics = listOf(InboundWebhookTopic.MEDIA_REQUESTS),
                        authMode = InboundWebhookAuthMode.HMAC_SHA256,
                        hmacScheme = InboundWebhookHmacScheme.SILO_V1,
                        signingSecret = "too-short",
                    ),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()

            val siloSecret = "silo_signing_secret_0123456789abcdef"
            val created =
                service
                    .createEndpoint(
                        admin,
                        CreateInboundWebhookCommand(
                            name = "Home Silo",
                            classifierKey = "silo",
                            sourceType = "silo",
                            sourceInstanceId = "srv-silo-1",
                            allowedTopics = listOf(InboundWebhookTopic.MEDIA_REQUESTS, InboundWebhookTopic.LIBRARY_CATALOG),
                            authMode = InboundWebhookAuthMode.HMAC_SHA256,
                            hmacScheme = InboundWebhookHmacScheme.SILO_V1,
                            signingSecret = siloSecret,
                            externalWebhookId = "silo-ch-1",
                        ),
                    ).shouldBeRight()
            created.secret shouldBe siloSecret
            created.endpoint.hmacScheme shouldBe InboundWebhookHmacScheme.SILO_V1
            created.endpoint.externalWebhookId shouldBe "silo-ch-1"

            val tsSec = nowMs.get() / 1_000L
            val body = """{"event":"request.submitted","channel_id":"silo-ch-1","test":false}""".toByteArray()
            val mac = javax.crypto.Mac.getInstance("HmacSHA256")
            mac.init(javax.crypto.spec.SecretKeySpec(siloSecret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            mac.update("$tsSec.".toByteArray(Charsets.US_ASCII))
            val sigHex = java.util.HexFormat.of().formatHex(mac.doFinal(body))

            val verified =
                service
                    .authenticate(
                        endpointId = created.endpoint.id,
                        rawHeaders =
                            mapOf(
                                "X-Silo-Event" to listOf("request.submitted"),
                                "X-Silo-Timestamp" to listOf(tsSec.toString()),
                                "X-Silo-Signature" to listOf("t=$tsSec,v1=$sigHex"),
                            ),
                        rawBody = body,
                    ).shouldBeRight()

            val processed = service.processVerified(verified).shouldBeRight()
            processed.outcome shouldBe InboundWebhookReceiptOutcome.ACCEPTED
            processed.topics shouldContainExactly listOf(InboundWebhookTopic.MEDIA_REQUESTS)
            submitted.single().sourceType shouldBe "silo"
            submitted.single().sourceInstanceId shouldBe "srv-silo-1"
            observedHeaders.single().first("x-silo-signature").shouldBeNull()

            // Mismatched X-Silo-Timestamp, expired timestamp, malformed signature, or tampered body -> 401
            service
                .authenticate(
                    endpointId = created.endpoint.id,
                    rawHeaders =
                        mapOf(
                            "X-Silo-Timestamp" to listOf((tsSec + 1).toString()),
                            "X-Silo-Signature" to listOf("t=$tsSec,v1=$sigHex"),
                        ),
                    rawBody = body,
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Unauthorized>()

            service
                .authenticate(
                    endpointId = created.endpoint.id,
                    rawHeaders = mapOf("X-Silo-Signature" to listOf("t=${tsSec - 600},v1=$sigHex")),
                    rawBody = body,
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Unauthorized>()

            service
                .authenticate(
                    endpointId = created.endpoint.id,
                    rawHeaders = mapOf("X-Silo-Signature" to listOf("bad-format")),
                    rawBody = body,
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Unauthorized>()

            service
                .authenticate(
                    endpointId = created.endpoint.id,
                    rawHeaders = mapOf("X-Silo-Signature" to listOf("t=$tsSec,v1=$sigHex")),
                    rawBody = """{"event":"request.submitted","tampered":true}""".toByteArray(),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Unauthorized>()

            // deleteEndpointsBySource cleans up bound endpoints
            service.deleteEndpointsBySource("silo", "srv-silo-1").shouldBeRight() shouldBe 1
            service.findEndpointsBySource(admin, "silo", "srv-silo-1").shouldBeRight() shouldBe emptyList()
        }

        test("updateEndpoint preserves an unchanged legacy classifier when disabled while rejecting new assignments") {
            val repo = InMemoryInboundWebhookRepository()
            val serviceWithSeerr =
                InboundWebhookService(
                    repository = repo,
                    triggerSink = InboundTriggerSink { TriggerSubmissionResult.ACCEPTED },
                    classifiers = listOf(GenericInboundWebhookClassifier(), SeerrInboundWebhookClassifier()),
                )
            val created =
                serviceWithSeerr
                    .createEndpoint(
                        admin,
                        CreateInboundWebhookCommand(
                            name = "Legacy Seerr Hook",
                            classifierKey = "seerr",
                            allowedTopics = listOf(InboundWebhookTopic.MEDIA_REQUESTS),
                            authMode = InboundWebhookAuthMode.BEARER_TOKEN,
                        ),
                    ).shouldBeRight()

            val serviceWithoutSeerr =
                InboundWebhookService(
                    repository = repo,
                    triggerSink = InboundTriggerSink { TriggerSubmissionResult.ACCEPTED },
                    classifiers = listOf(GenericInboundWebhookClassifier(), SiloInboundWebhookClassifier()),
                )

            // Cannot create a new endpoint with unregistered classifier
            serviceWithoutSeerr
                .createEndpoint(
                    admin,
                    CreateInboundWebhookCommand(
                        name = "New Seerr Hook",
                        classifierKey = "seerr",
                        allowedTopics = listOf(InboundWebhookTopic.MEDIA_REQUESTS),
                        authMode = InboundWebhookAuthMode.BEARER_TOKEN,
                    ),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()

            // Available classifiers exclude "seerr"
            serviceWithoutSeerr.listEndpoints(admin).shouldBeRight().availableClassifiers shouldContainExactly listOf("generic", "silo")

            // Editing/disabling pre-existing endpoint while keeping classifierKey="seerr" unchanged succeeds
            val updated =
                serviceWithoutSeerr
                    .updateEndpoint(
                        admin,
                        created.endpoint.id,
                        UpdateInboundWebhookCommand(
                            name = "Legacy Seerr Hook (Paused)",
                            classifierKey = "seerr",
                            enabled = false,
                        ),
                    ).shouldBeRight()
            updated.name shouldBe "Legacy Seerr Hook (Paused)"
            updated.classifierKey shouldBe "seerr"
            updated.enabled shouldBe false

            // Switching to an unregistered classifier still fails validation
            serviceWithoutSeerr
                .updateEndpoint(
                    admin,
                    created.endpoint.id,
                    UpdateInboundWebhookCommand(classifierKey = "nonexistent"),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
        }

        test("rejects disabled topics on create/add, fails closed on disabled Seerr endpoints, and ignores NO_HANDLER without relay") {
            val repo = InMemoryInboundWebhookRepository()
            val submitted = mutableListOf<InboundWebhookTrigger>()
            val relayed = mutableListOf<InboundWebhookTrigger>()
            val fullService =
                InboundWebhookService(
                    repository = repo,
                    triggerSink =
                        InboundTriggerSink { ev ->
                            submitted += ev
                            TriggerSubmissionResult.ACCEPTED
                        },
                    classifiers = listOf(GenericInboundWebhookClassifier(), SeerrInboundWebhookClassifier()),
                )

            val legacySeerr =
                fullService
                    .createEndpoint(
                        admin,
                        CreateInboundWebhookCommand(
                            name = "Legacy Seerr",
                            classifierKey = "seerr",
                            allowedTopics = listOf(InboundWebhookTopic.MEDIA_REQUESTS, InboundWebhookTopic.LIBRARY_CATALOG),
                            authMode = InboundWebhookAuthMode.BEARER_TOKEN,
                        ),
                    ).shouldBeRight()
            val genericLegacy =
                fullService
                    .createEndpoint(
                        admin,
                        CreateInboundWebhookCommand(
                            name = "Legacy Generic",
                            classifierKey = "generic",
                            allowedTopics = listOf(InboundWebhookTopic.MEDIA_REQUESTS),
                            authMode = InboundWebhookAuthMode.BEARER_TOKEN,
                        ),
                    ).shouldBeRight()

            val followerLeadership = MutableLeadershipState(initialLeader = false)
            val gatedService =
                InboundWebhookService(
                    repository = repo,
                    triggerSink =
                        InboundTriggerSink { ev ->
                            submitted += ev
                            TriggerSubmissionResult.NO_HANDLER
                        },
                    triggerRelayBus =
                        object : TriggerRelayBus {
                            override suspend fun publish(trigger: InboundWebhookTrigger): Either<MiruError, Unit> =
                                Unit.also { relayed += trigger }.right()

                            override fun addTriggerListener(listener: (InboundWebhookTrigger) -> Unit): () -> Unit = {}
                        },
                    leadershipState = followerLeadership,
                    classifiers = listOf(GenericInboundWebhookClassifier()),
                    enabledTopics = setOf(InboundWebhookTopic.LIBRARY_CATALOG, InboundWebhookTopic.LIVE_SESSIONS),
                    seerrIntegrationEnabled = false,
                )

            // Rejects disabled topic on create
            gatedService
                .createEndpoint(
                    admin,
                    CreateInboundWebhookCommand(
                        name = "Disabled Topic Hook",
                        classifierKey = "generic",
                        allowedTopics = listOf(InboundWebhookTopic.MEDIA_REQUESTS),
                        authMode = InboundWebhookAuthMode.BEARER_TOKEN,
                    ),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()

            // Rejects sourceType="seerr" on create and createManagedEndpointWithId when Seerr integration is disabled
            gatedService
                .createEndpoint(
                    admin,
                    CreateInboundWebhookCommand(
                        name = "Seerr Bound Hook",
                        classifierKey = "generic",
                        sourceType = "seerr",
                        sourceInstanceId = "seerr-1",
                        allowedTopics = listOf(InboundWebhookTopic.LIBRARY_CATALOG),
                        authMode = InboundWebhookAuthMode.BEARER_TOKEN,
                    ),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
            gatedService
                .createManagedEndpointWithId(
                    admin,
                    "11111111-2222-4333-8444-555555555555",
                    CreateInboundWebhookCommand(
                        name = "Managed Seerr Hook",
                        classifierKey = "generic",
                        sourceType = "seerr",
                        sourceInstanceId = "seerr-1",
                        allowedTopics = listOf(InboundWebhookTopic.LIBRARY_CATALOG),
                        authMode = InboundWebhookAuthMode.BEARER_TOKEN,
                    ),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()

            // Managed reconfigure paths also reject introducing newly disabled topics with 409
            gatedService
                .reconfigureEndpointWithFreshSecret(
                    admin,
                    genericLegacy.endpoint.id,
                    allowedTopics = listOf(InboundWebhookTopic.MEDIA_REQUESTS, InboundWebhookTopic.REPORTED_ISSUES),
                    externalWebhookId = null,
                    receiverBaseUrl = "https://miru.example.com",
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
            gatedService
                .replaceManagedEndpointConfigAndSecret(
                    admin,
                    genericLegacy.endpoint.id,
                    allowedTopics = listOf(InboundWebhookTopic.MEDIA_REQUESTS, InboundWebhookTopic.REPORTED_ISSUES),
                    signingSecret = "silo_secret_0123456789abcdef",
                    externalWebhookId = "ext-1",
                    receiverBaseUrl = "https://miru.example.com",
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()

            // Preserving legacy disabled topic on update succeeds, but adding a NEW disabled topic fails with 409
            gatedService
                .updateEndpoint(
                    admin,
                    genericLegacy.endpoint.id,
                    UpdateInboundWebhookCommand(
                        name = "Legacy Generic Renamed",
                        allowedTopics = listOf(InboundWebhookTopic.MEDIA_REQUESTS),
                    ),
                ).shouldBeRight()
            gatedService
                .updateEndpoint(
                    admin,
                    genericLegacy.endpoint.id,
                    UpdateInboundWebhookCommand(
                        allowedTopics = listOf(InboundWebhookTopic.MEDIA_REQUESTS, InboundWebhookTopic.REPORTED_ISSUES),
                    ),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()

            // Disabled Seerr endpoint fails closed instead of falling back to genericClassifier
            val seerrVerified =
                gatedService
                    .authenticate(
                        endpointId = legacySeerr.endpoint.id,
                        rawHeaders = mapOf("Authorization" to listOf("Bearer ${legacySeerr.secret}")),
                        rawBody = """{"notification_type":"MEDIA_PENDING"}""".toByteArray(),
                    ).shouldBeRight()
            val seerrProcessed = gatedService.processVerified(seerrVerified).shouldBeRight()
            seerrProcessed.outcome shouldBe InboundWebhookReceiptOutcome.IGNORED
            repo.receiptLog.last().outcomeCode shouldBe "seerr_integration_disabled"
            repo.receiptLog.last().eventLabel shouldBe "seerr_integration_disabled"

            // Endpoint whose allowedTopics are all disabled returns IGNORED ("feature_disabled") and never relays on follower
            val genericVerified =
                gatedService
                    .authenticate(
                        endpointId = genericLegacy.endpoint.id,
                        rawHeaders = mapOf("Authorization" to listOf("Bearer ${genericLegacy.secret}")),
                        rawBody = """{}""".toByteArray(),
                    ).shouldBeRight()
            val topicProcessed = gatedService.processVerified(genericVerified).shouldBeRight()
            topicProcessed.outcome shouldBe InboundWebhookReceiptOutcome.IGNORED
            topicProcessed.relayed shouldBe false
            repo.receiptLog.last().outcomeCode shouldBe "feature_disabled"

            // Leader trigger returning NO_HANDLER also results in IGNORED ("feature_disabled")
            val catalogEndpoint =
                gatedService
                    .createEndpoint(
                        admin,
                        CreateInboundWebhookCommand(
                            name = "Catalog Hook",
                            classifierKey = "generic",
                            allowedTopics = listOf(InboundWebhookTopic.LIBRARY_CATALOG),
                            authMode = InboundWebhookAuthMode.BEARER_TOKEN,
                        ),
                    ).shouldBeRight()
            val leaderNoHandlerService =
                InboundWebhookService(
                    repository = repo,
                    triggerSink = InboundTriggerSink { TriggerSubmissionResult.NO_HANDLER },
                    leadershipState = MutableLeadershipState(initialLeader = true),
                    classifiers = listOf(GenericInboundWebhookClassifier()),
                    enabledTopics = setOf(InboundWebhookTopic.LIBRARY_CATALOG),
                )
            val catalogVerified =
                leaderNoHandlerService
                    .authenticate(
                        endpointId = catalogEndpoint.endpoint.id,
                        rawHeaders = mapOf("Authorization" to listOf("Bearer ${catalogEndpoint.secret}")),
                        rawBody = """{}""".toByteArray(),
                    ).shouldBeRight()
            val noHandlerProcessed = leaderNoHandlerService.processVerified(catalogVerified).shouldBeRight()
            noHandlerProcessed.outcome shouldBe InboundWebhookReceiptOutcome.IGNORED
            repo.receiptLog.last().outcomeCode shouldBe "feature_disabled"
            relayed shouldBe emptyList()
        }
    })
