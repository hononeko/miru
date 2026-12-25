package app.hononeko.miru.leadership

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Coordinates leader election via [LeaderLock], serializing transitions so leader-only workers
 * always stop before leadership is released.
 */
class LeaderElectionCoordinator(
    private val leaderLock: LeaderLock,
    private val retryInterval: Duration = 1.seconds,
    private val healthCheckInterval: Duration = 5.seconds,
    private val onBeforeBecomeLeader: suspend () -> Unit = {},
    private val onLeadershipAcquired: suspend () -> Unit,
    private val onLeadershipLost: suspend () -> Unit,
    scope: CoroutineScope? = null,
    private val ownsScope: Boolean = scope == null,
    private val releaseTimeout: Duration = 5.seconds,
    private val leadershipState: MutableLeadershipState = MutableLeadershipState(initialLeader = false),
) : LeadershipState {
    private val scope: CoroutineScope =
        scope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("leader-election"))

    init {
        require(retryInterval.isPositive()) { "retryInterval must be positive" }
        require(healthCheckInterval.isPositive()) { "healthCheckInterval must be positive" }
        require(releaseTimeout.isPositive()) { "releaseTimeout must be positive" }
    }

    private val logger = LoggerFactory.getLogger(LeaderElectionCoordinator::class.java)
    override val state: StateFlow<Boolean> = leadershipState.state
    override val isLeader: Boolean
        get() = leadershipState.isLeader

    private val lifecycleLock = Any()
    private val transitionMutex = Mutex()
    private val stopping = AtomicBoolean(false)
    private var loopJob: Job? = null
    private var workersStarted = false

    fun start() {
        synchronized(lifecycleLock) {
            if (stopping.get() || loopJob?.isActive == true) {
                return
            }
            loopJob = scope.launch(CoroutineName("leader-election-loop")) { runElectionLoop() }
        }
    }

    suspend fun stop() {
        stopping.set(true)
        val currentJob = synchronized(lifecycleLock) { loopJob }
        currentJob?.cancelAndJoin()
        synchronized(lifecycleLock) {
            if (loopJob === currentJob) {
                loopJob = null
            }
        }
        stepDownFromLeader()
        if (ownsScope) {
            scope.cancel()
        }
    }

    private suspend fun runElectionLoop() {
        while (currentCoroutineContext().isActive && !stopping.get()) {
            if (!isLeader) {
                if (leaderLock.tryAcquire()) {
                    if (!promoteToLeader()) {
                        break
                    }
                } else {
                    delay(retryInterval)
                }
            } else {
                delay(healthCheckInterval)
                if (stopping.get()) {
                    break
                }
                if (!leaderLock.verifyHeld()) {
                    logger.warn("PostgreSQL advisory leader lock no longer held; stepping down to follower")
                    stepDownFromLeader()
                }
            }
        }
    }

    private suspend fun promoteToLeader(): Boolean {
        var startupFailed = false
        transitionMutex.withLock {
            if (stopping.get()) {
                withContext(NonCancellable) {
                    releaseLockBounded()
                }
                return false
            }
            logger.info("Acquired cluster leadership; invalidating caches and starting leader workers")
            try {
                onBeforeBecomeLeader()
                leadershipState.setLeader(true)
                workersStarted = true
                onLeadershipAcquired()
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Throwable) {
                logger.error("Failed to promote node to leader; relinquishing leadership", ex)
                val shouldStopWorkers = leadershipState.isLeader || workersStarted
                leadershipState.setLeader(false)
                withContext(NonCancellable) {
                    try {
                        if (shouldStopWorkers) {
                            onLeadershipLost()
                        }
                    } catch (lostEx: Throwable) {
                        logger.error("Failed to stop leader workers after startup failure", lostEx)
                    } finally {
                        workersStarted = false
                        releaseLockBounded()
                    }
                }
                startupFailed = true
            }
        }
        if (startupFailed) {
            delay(retryInterval)
        }
        return true
    }

    private suspend fun stepDownFromLeader() {
        transitionMutex.withLock {
            withContext(NonCancellable) {
                try {
                    if (leadershipState.isLeader || workersStarted) {
                        leadershipState.setLeader(false)
                        try {
                            onLeadershipLost()
                        } catch (ex: Throwable) {
                            logger.error("Error stopping leader background workers during step-down", ex)
                        } finally {
                            workersStarted = false
                        }
                    }
                } finally {
                    releaseLockBounded()
                }
            }
        }
    }

    private suspend fun releaseLockBounded() {
        val released =
            withTimeoutOrNull(releaseTimeout) {
                leaderLock.release()
                true
            } ?: false
        if (!released) {
            logger.warn("Timed out after {} releasing PostgreSQL advisory leader lock", releaseTimeout)
        }
    }
}
