package app.hononeko.miru.webhook.engine

private const val MILLIS_PER_SECOND = 1_000L

/**
 * Bounded per-(target, event, scope) cooldown tracker used by [WebhookRail] to prevent alert storms.
 *
 * Not thread-safe on its own; callers serialize access (e.g. under [WebhookRail]'s mutex).
 */
class WebhookCooldownTracker(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    init {
        require(maxEntries >= 1) { "maxEntries must be >= 1" }
    }

    private data class CooldownKey(
        val targetId: String,
        val eventKey: String,
        val scopeKey: String,
    )

    private val lastFiredMs = linkedMapOf<CooldownKey, Long>()

    val size: Int
        get() = lastFiredMs.size

    fun tryAcquire(
        targetId: String,
        eventKey: String,
        scopeKey: String,
        cooldownSeconds: Int,
        nowMs: Long,
    ): Boolean {
        val key = CooldownKey(targetId = targetId, eventKey = eventKey, scopeKey = scopeKey)
        val cooldownMs = cooldownSeconds.toLong() * MILLIS_PER_SECOND
        val previous = lastFiredMs[key]
        if (previous != null && cooldownMs > 0L && nowMs - previous < cooldownMs) {
            return false
        }
        // Re-insert so recently active keys are not prematurely evicted ahead of older ones
        lastFiredMs.remove(key)
        lastFiredMs[key] = nowMs
        if (lastFiredMs.size > maxEntries) {
            val oldestKey = lastFiredMs.keys.firstOrNull()
            if (oldestKey != null) {
                lastFiredMs.remove(oldestKey)
            }
        }
        return true
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 4_096
    }
}
