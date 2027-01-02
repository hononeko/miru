package app.hononeko.miru.webhook.inbound

import app.hononeko.miru.adapter.RealtimeLifecycle
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.util.Locale

/** Authentication scheme enforced for an inbound webhook endpoint. */
@Serializable
enum class InboundWebhookAuthMode(
    val wireValue: String,
) {
    @SerialName("bearer_token")
    BEARER_TOKEN("bearer_token"),

    @SerialName("header_token")
    HEADER_TOKEN("header_token"),

    @SerialName("hmac_sha256")
    HMAC_SHA256("hmac_sha256"),
    ;

    companion object {
        private val byWireValue: Map<String, InboundWebhookAuthMode> = entries.associateBy { it.wireValue }

        fun fromWireValue(raw: String): InboundWebhookAuthMode? = byWireValue[raw.trim().lowercase(Locale.ROOT)]
    }
}

/** Wire signature scheme enforced when [InboundWebhookAuthMode.HMAC_SHA256] is selected. */
@Serializable
enum class InboundWebhookHmacScheme(
    val wireValue: String,
) {
    /** Miru default: `X-Miru-Timestamp` + `X-Miru-Signature-256: sha256=<64-hex>` over `"$ts." + rawBody`. */
    @SerialName("miru_v1")
    MIRU_V1("miru_v1"),

    /** Silo generic webhook / server channel: `X-Silo-Signature: t=<ts>,v1=<64-hex>` over `"$ts." + rawBody`. */
    @SerialName("silo_v1")
    SILO_V1("silo_v1"),
    ;

    companion object {
        private val byWireValue: Map<String, InboundWebhookHmacScheme> = entries.associateBy { it.wireValue }

        fun fromWireValue(raw: String): InboundWebhookHmacScheme? = byWireValue[raw.trim().lowercase(Locale.ROOT)]
    }
}

/**
 * Coarse domain topic that an inbound webhook endpoint is permitted to nudge.
 * Domain handlers register against these topics in `:miru-app` composition.
 */
@Serializable
enum class InboundWebhookTopic(
    val wireValue: String,
) {
    @SerialName("media_requests")
    MEDIA_REQUESTS("media_requests"),

    @SerialName("reported_issues")
    REPORTED_ISSUES("reported_issues"),

    @SerialName("library_catalog")
    LIBRARY_CATALOG("library_catalog"),

    @SerialName("live_sessions")
    LIVE_SESSIONS("live_sessions"),
    ;

    companion object {
        private val byWireValue: Map<String, InboundWebhookTopic> = entries.associateBy { it.wireValue }

        fun fromWireValue(raw: String): InboundWebhookTopic? = byWireValue[raw.trim().lowercase(Locale.ROOT)]
    }
}

/**
 * Case-insensitive read-only view of non-sensitive HTTP headers exposed to [InboundWebhookClassifier]
 * implementations after stripping credential and signature headers.
 */
class InboundWebhookHeaders private constructor(
    private val normalized: Map<String, List<String>>,
) {
    fun first(name: String): String? = normalized[name.lowercase(Locale.ROOT)]?.firstOrNull()

    fun all(name: String): List<String> = normalized[name.lowercase(Locale.ROOT)].orEmpty()

    fun names(): Set<String> = normalized.keys

    override fun equals(other: Any?): Boolean = other is InboundWebhookHeaders && normalized == other.normalized

    override fun hashCode(): Int = normalized.hashCode()

    override fun toString(): String = "InboundWebhookHeaders(names=${normalized.keys.sorted()})"

    companion object {
        val EMPTY: InboundWebhookHeaders = InboundWebhookHeaders(emptyMap())

        val DEFAULT_BLOCKED_HEADER_NAMES: Set<String> =
            setOf(
                "authorization",
                "cookie",
                "proxy-authorization",
                "x-api-key",
                "x-miru-signature-256",
                "x-silo-signature",
            )

        fun fromSanitized(
            rawHeaders: Map<String, List<String>>,
            extraBlockedHeaderNames: Set<String> = emptySet(),
        ): InboundWebhookHeaders {
            val blocked =
                buildSet {
                    addAll(DEFAULT_BLOCKED_HEADER_NAMES)
                    extraBlockedHeaderNames.forEach { raw ->
                        val lower = raw.trim().lowercase(Locale.ROOT)
                        if (lower.isNotEmpty()) add(lower)
                    }
                }
            val merged = LinkedHashMap<String, MutableList<String>>()
            for ((rawName, rawValues) in rawHeaders) {
                val key = rawName.trim().lowercase(Locale.ROOT)
                if (key.isEmpty() || key in blocked) continue
                val bucket = merged.getOrPut(key) { mutableListOf() }
                bucket.addAll(rawValues)
            }
            val frozen = merged.mapValues { (_, values) -> values.toList() }
            return InboundWebhookHeaders(frozen)
        }
    }
}

/**
 * Advisory classification returned by an [InboundWebhookClassifier] after authentication succeeds.
 * Never trusted to bypass an endpoint's granted `allowedTopics` or mutate domain state directly.
 */
sealed interface InboundWebhookClassification {
    val eventLabel: String?

    data class TestPing(
        override val eventLabel: String? = null,
    ) : InboundWebhookClassification

    data class Ignore(
        override val eventLabel: String? = null,
    ) : InboundWebhookClassification

    data class Trigger(
        val topics: Set<InboundWebhookTopic>,
        override val eventLabel: String? = null,
    ) : InboundWebhookClassification

    data class FallbackAll(
        override val eventLabel: String? = null,
    ) : InboundWebhookClassification
}

/**
 * Pluggable, stateless payload classifier registered by [classifierKey] (e.g. `"generic"`).
 * Implementations must be total (never throw on empty/malformed bodies) and bounded-memory.
 */
interface InboundWebhookClassifier {
    val classifierKey: String

    fun classify(
        headers: InboundWebhookHeaders,
        rawBody: ByteArray,
    ): InboundWebhookClassification
}

/**
 * Normalized, trusted internal wakeup signal passed to the coalescing coordinator or HA relay bus.
 * Deliberately excludes raw payloads, HTTP headers, and secrets.
 */
@Serializable
data class InboundWebhookTrigger(
    val endpointId: String,
    val topic: InboundWebhookTopic,
    val sourceType: String? = null,
    val sourceInstanceId: String? = null,
    val receivedAtMs: Long,
)

/** Domain-side consumer registered with the trigger coordinator at application startup. */
fun interface InboundWebhookHandler {
    suspend fun handle(trigger: InboundWebhookTrigger): Either<MiruError, Unit>
}

/** Result of submitting a verified trigger to the local coalescing coordinator. */
enum class TriggerSubmissionResult {
    ACCEPTED,
    NO_HANDLER,
    NOT_RUNNING,
}

/** Non-blocking local submission port implemented by the coalescing coordinator. */
fun interface InboundTriggerSink {
    fun submit(trigger: InboundWebhookTrigger): TriggerSubmissionResult
}

/** Compact JSON wire codec for cross-replica PostgreSQL `LISTEN/NOTIFY` trigger relay payloads. */
object TriggerRelayCodec {
    const val DEFAULT_CHANNEL: String = "miru_inbound_trigger"
    const val MAX_PAYLOAD_BYTES: Int = 1024

    fun encode(trigger: InboundWebhookTrigger): Either<MiruError.ValidationError, String> {
        val json = MiruJson.encodeToString(trigger)
        val byteLen = json.toByteArray(Charsets.UTF_8).size
        return if (byteLen > MAX_PAYLOAD_BYTES) {
            Either.Left(
                MiruError.ValidationError("Inbound webhook trigger relay payload exceeds $MAX_PAYLOAD_BYTES bytes"),
            )
        } else {
            Either.Right(json)
        }
    }

    fun decode(payload: String): InboundWebhookTrigger? =
        Either
            .catch { MiruJson.decodeFromString<InboundWebhookTrigger>(payload) }
            .getOrNull()
}

/** Cross-replica trigger relay port (no-op on single-node SQLite; PostgreSQL `LISTEN/NOTIFY` in HA). */
interface TriggerRelayBus :
    RealtimeLifecycle,
    AutoCloseable {
    suspend fun publish(trigger: InboundWebhookTrigger): Either<MiruError, Unit>

    fun addTriggerListener(listener: (InboundWebhookTrigger) -> Unit): () -> Unit

    override fun start() {}

    override suspend fun stop() {}

    override fun close() {}

    companion object {
        val Noop: TriggerRelayBus =
            object : TriggerRelayBus {
                override suspend fun publish(trigger: InboundWebhookTrigger): Either<MiruError, Unit> = Either.Right(Unit)

                override fun addTriggerListener(listener: (InboundWebhookTrigger) -> Unit): () -> Unit = {}
            }
    }
}

/** Bounded Prometheus label values for `miru_inbound_webhook_requests_total{classifier, outcome}`. */
enum class InboundWebhookRequestOutcome(
    val wireValue: String,
) {
    ACCEPTED("accepted"),
    TEST_PING("test_ping"),
    IGNORED("ignored"),
    UNAUTHORIZED("unauthorized"),
    DECRYPT_ERROR("decrypt_error"),
    RATE_LIMITED("rate_limited"),
    PAYLOAD_TOO_LARGE("payload_too_large"),
    UNSUPPORTED_ENCODING("unsupported_encoding"),
    RELAYED("relayed"),
    RELAY_FAILED("relay_failed"),
}

/** Bounded Prometheus label values for `miru_inbound_trigger_executions_total{topic, outcome}`. */
enum class InboundTriggerOutcome(
    val wireValue: String,
) {
    SUCCEEDED("succeeded"),
    FAILED("failed"),
    COALESCED("coalesced"),
    OVERFLOW_FALLBACK("overflow_fallback"),
    DROPPED_NO_HANDLER("dropped_no_handler"),
}

/** Synchronous telemetry hook wired into `:miru-app` Prometheus binders. */
interface InboundWebhookMetricsListener {
    fun onRequest(
        classifier: String,
        outcome: InboundWebhookRequestOutcome,
    ) {}

    fun onTriggerOutcome(
        topic: InboundWebhookTopic,
        outcome: InboundTriggerOutcome,
    ) {}

    fun onTriggerExecutionDuration(
        topic: InboundWebhookTopic,
        durationNanos: Long,
    ) {}

    companion object {
        const val UNKNOWN_CLASSIFIER: String = "unknown"
        val Noop: InboundWebhookMetricsListener = object : InboundWebhookMetricsListener {}
    }
}
