package app.hononeko.miru.adapter.runtime

import app.hononeko.miru.adapter.ReconcileHealthSignal
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either

data class ReachabilityTransition(
    val previousReachable: Boolean?,
    val effectiveSignal: ReconcileHealthSignal,
    val recoveredFromFailure: Boolean,
)

/**
 * Hysteresis state machine for UI/API server reachability.
 *
 * Background reconcile failures on a previously-healthy server keep `reachable = true` until
 * [failureThreshold] consecutive failures or [failureWindowMs] of sustained failures elapse,
 * preventing transient timeouts from flapping servers offline. Auth failures, initial failures
 * before a server has ever succeeded, and explicit live admin health checks update reachability
 * immediately.
 */
class ServerReachabilityTracker(
    private val failureThreshold: Int = DEFAULT_UNHEALTHY_FAILURE_THRESHOLD,
    private val failureWindowMs: Long = DEFAULT_UNHEALTHY_WINDOW_MS,
) {
    init {
        require(failureThreshold >= 1) { "failureThreshold must be >= 1" }
        require(failureWindowMs >= 0L) { "failureWindowMs must be >= 0" }
    }

    private val lock = Any()
    private var hasEverSucceeded = false
    private var consecutiveFailures = 0
    private var firstFailureAtMs: Long? = null
    private var current: ReconcileHealthSignal? = null

    fun currentHealth(): ReconcileHealthSignal? = synchronized(lock) { current }

    fun hasPendingFailuresOrOffline(): Boolean =
        synchronized(lock) {
            current?.reachable == false || consecutiveFailures > 0
        }

    fun reset() {
        synchronized(lock) {
            hasEverSucceeded = false
            consecutiveFailures = 0
            firstFailureAtMs = null
            current = null
        }
    }

    fun recordReconcileOutcome(
        outcome: Either<MiruError, Unit>,
        nowMs: Long,
        serverId: String?,
    ): ReachabilityTransition =
        synchronized(lock) {
            val previousReachable = current?.reachable
            val hadPriorFailure = previousReachable == false || consecutiveFailures > 0
            val next =
                outcome.fold(
                    ifRight = {
                        hasEverSucceeded = true
                        consecutiveFailures = 0
                        firstFailureAtMs = null
                        ReconcileHealthSignal(
                            reachable = true,
                            errorMessage = null,
                            timestampMs = nowMs,
                            serverId = serverId,
                        )
                    },
                    ifLeft = { err ->
                        consecutiveFailures++
                        val firstFail = firstFailureAtMs ?: nowMs.also { firstFailureAtMs = it }
                        val isAuthError = err is MiruError.UpstreamAuthError
                        val thresholdReached =
                            consecutiveFailures >= failureThreshold ||
                                (nowMs - firstFail) >= failureWindowMs
                        if (isAuthError || !hasEverSucceeded || thresholdReached) {
                            ReconcileHealthSignal(
                                reachable = false,
                                errorMessage = err.message,
                                timestampMs = nowMs,
                                serverId = serverId,
                            )
                        } else {
                            ReconcileHealthSignal(
                                reachable = true,
                                errorMessage = null,
                                timestampMs = current?.timestampMs ?: nowMs,
                                serverId = serverId ?: current?.serverId,
                            )
                        }
                    },
                )
            current = next
            ReachabilityTransition(
                previousReachable = previousReachable,
                effectiveSignal = next,
                recoveredFromFailure = outcome.isRight() && hadPriorFailure,
            )
        }

    fun recordLiveHealthCheck(
        outcome: Either<MiruError, ServerIdentity>,
        nowMs: Long,
        serverId: String?,
    ): ReachabilityTransition =
        synchronized(lock) {
            val previousReachable = current?.reachable
            val hadPriorFailure = previousReachable == false || consecutiveFailures > 0
            val next =
                outcome.fold(
                    ifRight = {
                        hasEverSucceeded = true
                        consecutiveFailures = 0
                        firstFailureAtMs = null
                        ReconcileHealthSignal(
                            reachable = true,
                            errorMessage = null,
                            timestampMs = nowMs,
                            serverId = serverId,
                        )
                    },
                    ifLeft = { err ->
                        consecutiveFailures = maxOf(consecutiveFailures + 1, failureThreshold)
                        if (firstFailureAtMs == null) {
                            firstFailureAtMs = nowMs
                        }
                        ReconcileHealthSignal(
                            reachable = false,
                            errorMessage = err.message,
                            timestampMs = nowMs,
                            serverId = serverId,
                        )
                    },
                )
            current = next
            ReachabilityTransition(
                previousReachable = previousReachable,
                effectiveSignal = next,
                recoveredFromFailure = outcome.isRight() && hadPriorFailure,
            )
        }

    companion object {
        const val DEFAULT_UNHEALTHY_FAILURE_THRESHOLD = 3
        const val DEFAULT_UNHEALTHY_WINDOW_MS = 60_000L
    }
}
