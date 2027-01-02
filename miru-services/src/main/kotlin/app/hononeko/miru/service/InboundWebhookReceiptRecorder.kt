package app.hononeko.miru.service

import app.hononeko.miru.persistence.model.InboundWebhookEndpointRecord
import app.hononeko.miru.persistence.model.InboundWebhookReceiptRecord
import app.hononeko.miru.persistence.model.InboundWebhookReceiptStatus
import app.hononeko.miru.persistence.repository.InboundWebhookRepository
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import org.slf4j.LoggerFactory
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private const val MAX_THROTTLE_ENTRIES = 4_096
private const val DEFAULT_FAILURE_LOG_THROTTLE_MS = 5_000L

/**
 * Persists inbound webhook receipt telemetry and bounded receipt-log rows without write amplification:
 * - Endpoint summary (`last_received_at_ms` / `last_event_label`): `TestPing` writes unconditionally;
 *   regular/ignored deliveries throttle DB writes per endpoint to once per [receiptThrottleMs] using a
 *   conditional monotonic update.
 * - Receipt log (`inbound_webhook_receipts`): records accepted, test-ping, ignored, and failed deliveries
 *   with oldest-row pruning. Failure logs (`401`/`413`/`415`/`429`/`503`) are independently throttled per
 *   endpoint ([failureLogThrottleMs]) so the first failure is visible immediately while auth-error loops
 *   cannot flood the database.
 */
internal class InboundWebhookReceiptRecorder(
    private val repository: InboundWebhookRepository,
    private val receiptThrottleMs: Long,
    private val failureLogThrottleMs: Long = DEFAULT_FAILURE_LOG_THROTTLE_MS,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
) {
    private val logger = LoggerFactory.getLogger(InboundWebhookReceiptRecorder::class.java)
    private val lastReceiptWriteAtMs = ConcurrentHashMap<String, Long>()
    private val lastFailureLogAtMs = ConcurrentHashMap<String, Long>()

    suspend fun recordTestPing(
        endpoint: InboundWebhookEndpointRecord,
        receivedAtMs: Long,
        eventLabel: String?,
    ) {
        repository.recordReceiptUnconditional(endpoint.id, receivedAtMs, eventLabel).fold(
            ifLeft = { err ->
                logger.warn("Failed recording TestPing receipt for inbound webhook {}: {}", endpoint.id, err.message)
            },
            ifRight = {
                recordThrottleWatermark(endpoint.id, receivedAtMs)
            },
        )
        appendReceiptRow(
            InboundWebhookReceiptRecord(
                id = idGenerator(),
                endpointId = endpoint.id,
                endpointName = endpoint.name,
                status = InboundWebhookReceiptStatus.TEST_PING,
                httpStatus = HTTP_OK,
                outcomeCode = "test_ping",
                eventLabel = eventLabel,
                receivedAtMs = receivedAtMs,
            ),
        )
    }

    suspend fun recordAccepted(
        endpoint: InboundWebhookEndpointRecord,
        receivedAtMs: Long,
        eventLabel: String?,
        triggeredTopics: List<InboundWebhookTopic>,
        relayed: Boolean,
    ) {
        recordThrottledSummary(endpoint.id, receivedAtMs, eventLabel)
        appendReceiptRow(
            InboundWebhookReceiptRecord(
                id = idGenerator(),
                endpointId = endpoint.id,
                endpointName = endpoint.name,
                status = InboundWebhookReceiptStatus.ACCEPTED,
                httpStatus = HTTP_ACCEPTED,
                outcomeCode = if (relayed) "relayed" else "accepted",
                eventLabel = eventLabel,
                triggeredTopics = triggeredTopics,
                receivedAtMs = receivedAtMs,
            ),
        )
    }

    suspend fun recordIgnored(
        endpoint: InboundWebhookEndpointRecord,
        receivedAtMs: Long,
        eventLabel: String?,
        outcomeCode: String = "ignored",
    ) {
        recordThrottledSummary(endpoint.id, receivedAtMs, eventLabel)
        appendReceiptRow(
            InboundWebhookReceiptRecord(
                id = idGenerator(),
                endpointId = endpoint.id,
                endpointName = endpoint.name,
                status = InboundWebhookReceiptStatus.IGNORED,
                httpStatus = HTTP_ACCEPTED,
                outcomeCode = outcomeCode,
                eventLabel = eventLabel,
                receivedAtMs = receivedAtMs,
            ),
        )
    }

    suspend fun recordFailureThrottled(
        endpoint: InboundWebhookEndpointRecord,
        receivedAtMs: Long,
        httpStatus: Int,
        outcomeCode: String,
        errorMessage: String,
    ) {
        if (!tryAcquireSlot(lastFailureLogAtMs, endpoint.id, receivedAtMs, failureLogThrottleMs)) return
        val succeeded =
            appendReceiptRow(
                InboundWebhookReceiptRecord(
                    id = idGenerator(),
                    endpointId = endpoint.id,
                    endpointName = endpoint.name,
                    status = InboundWebhookReceiptStatus.FAILED,
                    httpStatus = httpStatus,
                    outcomeCode = outcomeCode,
                    errorMessage = errorMessage,
                    receivedAtMs = receivedAtMs,
                ),
            )
        if (!succeeded) {
            lastFailureLogAtMs.remove(endpoint.id, receivedAtMs)
        }
    }

    fun tryReservePreAuthFailureSlot(
        endpointId: String,
        receivedAtMs: Long,
    ): Boolean = tryAcquireSlot(lastFailureLogAtMs, endpointId, receivedAtMs, failureLogThrottleMs)

    suspend fun recordReservedFailure(
        endpoint: InboundWebhookEndpointRecord,
        receivedAtMs: Long,
        httpStatus: Int,
        outcomeCode: String,
        errorMessage: String,
    ) {
        val succeeded =
            appendReceiptRow(
                InboundWebhookReceiptRecord(
                    id = idGenerator(),
                    endpointId = endpoint.id,
                    endpointName = endpoint.name,
                    status = InboundWebhookReceiptStatus.FAILED,
                    httpStatus = httpStatus,
                    outcomeCode = outcomeCode,
                    errorMessage = errorMessage,
                    receivedAtMs = receivedAtMs,
                ),
            )
        if (!succeeded) {
            lastFailureLogAtMs.remove(endpoint.id, receivedAtMs)
        }
    }

    fun releaseReservedFailureSlot(
        endpointId: String,
        receivedAtMs: Long,
    ) {
        lastFailureLogAtMs.remove(endpointId, receivedAtMs)
    }

    fun evict(endpointId: String) {
        lastReceiptWriteAtMs.remove(endpointId)
        lastFailureLogAtMs.remove(endpointId)
    }

    private suspend fun recordThrottledSummary(
        endpointId: String,
        receivedAtMs: Long,
        eventLabel: String?,
    ) {
        if (!tryAcquireSlot(lastReceiptWriteAtMs, endpointId, receivedAtMs, receiptThrottleMs)) return
        repository.recordReceiptMonotonic(endpointId, receivedAtMs, eventLabel).onLeft { err ->
            logger.warn("Failed recording monotonic receipt for inbound webhook {}: {}", endpointId, err.message)
            lastReceiptWriteAtMs.remove(endpointId, receivedAtMs)
        }
    }

    private suspend fun appendReceiptRow(record: InboundWebhookReceiptRecord): Boolean =
        repository.insertReceipt(record).fold(
            ifLeft = { err ->
                logger.warn("Failed inserting inbound webhook receipt log for {}: {}", record.endpointId, err.message)
                false
            },
            ifRight = { true },
        )

    private fun tryAcquireSlot(
        slots: ConcurrentHashMap<String, Long>,
        endpointId: String,
        nowMs: Long,
        throttleMs: Long,
    ): Boolean {
        if (slots.size >= MAX_THROTTLE_ENTRIES && !slots.containsKey(endpointId)) {
            slots.clear()
        }
        var acquired = false
        slots.compute(endpointId) { _, prev ->
            if (prev == null || nowMs - prev >= throttleMs) {
                acquired = true
                nowMs
            } else {
                prev
            }
        }
        return acquired
    }

    private fun recordThrottleWatermark(
        endpointId: String,
        nowMs: Long,
    ) {
        if (lastReceiptWriteAtMs.size >= MAX_THROTTLE_ENTRIES && !lastReceiptWriteAtMs.containsKey(endpointId)) {
            lastReceiptWriteAtMs.clear()
        }
        lastReceiptWriteAtMs.compute(endpointId) { _, prev ->
            if (prev == null || nowMs > prev) nowMs else prev
        }
    }

    private companion object {
        const val HTTP_OK = 200
        const val HTTP_ACCEPTED = 202
    }
}
