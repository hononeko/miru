package app.hononeko.miru.persistence.model

import java.nio.charset.StandardCharsets
import java.util.Base64

enum class ScheduledJobTriggerType {
    CRON,
    MANUAL,
    STARTUP,
}

enum class ScheduledJobRunStatus {
    RUNNING,
    SUCCEEDED,
    FAILED,
    CANCELLED,
}

data class ScheduledJobRecord(
    val jobId: String,
    val enabled: Boolean = true,
    val cronExpression: String? = null,
    val runOnStartup: Boolean? = null,
    val lastRunAtMs: Long? = null,
    val lastStatus: ScheduledJobRunStatus? = null,
    val lastDurationMs: Long? = null,
    val lastSummary: String? = null,
    val lastError: String? = null,
    val nextRunAtMs: Long? = null,
    val updatedAtMs: Long,
)

data class ScheduledJobRunRecord(
    val id: String,
    val jobId: String,
    val triggerType: ScheduledJobTriggerType,
    val startedAtMs: Long,
    val finishedAtMs: Long? = null,
    val durationMs: Long? = null,
    val status: ScheduledJobRunStatus,
    val summary: String? = null,
    val errorDetail: String? = null,
)

/**
 * Opaque keyset pagination cursor positioned at a `(started_at_ms, id)` boundary for
 * scheduled job run history ordered newest first.
 */
data class ScheduledJobRunCursor(
    val startedAtMs: Long,
    val id: String,
) {
    fun encode(): String {
        val payload = "$CURSOR_VERSION:$startedAtMs:$id"
        return Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray(StandardCharsets.UTF_8))
    }

    companion object {
        private const val CURSOR_VERSION = "v1"
        private const val MAX_CURSOR_LENGTH = 512

        fun decode(raw: String): ScheduledJobRunCursor? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_CURSOR_LENGTH) return null
            val decodedBytes =
                try {
                    Base64.getUrlDecoder().decode(trimmed)
                } catch (_: IllegalArgumentException) {
                    return null
                }
            val payload = String(decodedBytes, StandardCharsets.UTF_8)
            val parts = payload.split(":", limit = 3)
            if (parts.size != 3 || parts[0] != CURSOR_VERSION) return null
            val startedAtMs = parts[1].toLongOrNull() ?: return null
            if (startedAtMs.toString() != parts[1]) return null
            val id = parts[2]
            if (id.isBlank()) return null
            return ScheduledJobRunCursor(startedAtMs = startedAtMs, id = id)
        }
    }
}

data class ScheduledJobRunPage(
    val runs: List<ScheduledJobRunRecord>,
    val nextCursor: ScheduledJobRunCursor? = null,
    val hasMore: Boolean = nextCursor != null,
)
