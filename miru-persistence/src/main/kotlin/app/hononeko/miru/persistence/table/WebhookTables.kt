package app.hononeko.miru.persistence.table

import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table

object WebhookTargetsTable : Table("webhook_targets") {
    val id = text("id")
    val name = text("name")
    val url = text("url")
    val enabled = bool("enabled").default(true)
    val subscribedEvents = text("subscribed_events")
    val encryptedSigningSecret = text("encrypted_signing_secret").nullable()
    val authHeaderName = text("auth_header_name").nullable()
    val encryptedAuthHeaderValue = text("encrypted_auth_header_value").nullable()
    val cooldownSeconds = integer("cooldown_seconds").default(60)
    val concurrentStreamThreshold = integer("concurrent_stream_threshold").default(3)
    val bufferingSpikeThreshold = integer("buffering_spike_threshold").default(3)
    val bufferingWindowSeconds = integer("buffering_window_seconds").default(120)
    val transcode4kOnly = bool("transcode_4k_only").default(false)
    val transcodeSwOnly = bool("transcode_sw_only").default(false)
    val bandwidthThresholdMbps = integer("bandwidth_threshold_mbps").default(50)
    val bandwidthWanOnly = bool("bandwidth_wan_only").default(true)
    val staleMediaUnwatchedDays = integer("stale_media_unwatched_days").default(180)
    val serverScope = text("server_scope").default("ALL")
    val createdAtMs = long("created_at_ms")
    val updatedAtMs = long("updated_at_ms")

    override val primaryKey = PrimaryKey(id)
}

object WebhookTargetServersTable : Table("webhook_target_servers") {
    val targetId = text("target_id").references(WebhookTargetsTable.id, onDelete = ReferenceOption.CASCADE)
    val serverId = text("server_id").references(MediaServersTable.id, onDelete = ReferenceOption.CASCADE)

    override val primaryKey = PrimaryKey(targetId, serverId)
}

object WebhookDeliveriesTable : Table("webhook_deliveries") {
    val id = text("id")
    val targetId = text("target_id").references(WebhookTargetsTable.id, onDelete = ReferenceOption.CASCADE)
    val targetName = text("target_name")
    val eventId = text("event_id")
    val eventType = text("event_type")
    val status = text("status")
    val attemptCount = integer("attempt_count").default(0)
    val httpStatus = integer("http_status").nullable()
    val durationMs = integer("duration_ms").nullable()
    val errorMessage = text("error_message").nullable()
    val createdAtMs = long("created_at_ms")
    val completedAtMs = long("completed_at_ms").nullable()

    override val primaryKey = PrimaryKey(id)
}

object InboundWebhookEndpointsTable : Table("inbound_webhook_endpoints") {
    val id = text("id")
    val name = text("name")
    val classifierKey = text("classifier_key").default("generic")
    val sourceType = text("source_type").nullable()
    val sourceInstanceId = text("source_instance_id").nullable()
    val allowedTopics = text("allowed_topics")
    val authMode = text("auth_mode")
    val hmacScheme = text("hmac_scheme").default("miru_v1")
    val authHeaderName = text("auth_header_name").nullable()
    val secretHash = text("secret_hash").nullable()
    val encryptedSecret = text("encrypted_secret").nullable()
    val secretPrefix = text("secret_prefix")
    val externalWebhookId = text("external_webhook_id").nullable()
    val receiverBaseUrl = text("receiver_base_url").nullable()
    val enabled = bool("enabled").default(true)
    val lastReceivedAtMs = long("last_received_at_ms").nullable()
    val lastEventLabel = text("last_event_label").nullable()
    val createdAtMs = long("created_at_ms")
    val updatedAtMs = long("updated_at_ms")

    override val primaryKey = PrimaryKey(id)
}

object InboundWebhookReceiptsTable : Table("inbound_webhook_receipts") {
    val id = text("id")
    val endpointId = text("endpoint_id").references(InboundWebhookEndpointsTable.id, onDelete = ReferenceOption.CASCADE)
    val endpointName = text("endpoint_name")
    val status = text("status")
    val httpStatus = integer("http_status")
    val outcomeCode = text("outcome_code")
    val eventLabel = text("event_label").nullable()
    val triggeredTopics = text("triggered_topics").default("")
    val errorMessage = text("error_message").nullable()
    val receivedAtMs = long("received_at_ms")

    override val primaryKey = PrimaryKey(id)
}
