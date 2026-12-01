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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Coordinates leader election via [LeaderLock], serializing transitions so leader-only workers
 * always stop before leadership is released.
 */
@Suppress("LongParameterList")
class LeaderElectionCoordinator(
    private val leaderLock: LeaderLock,
    private val retryInterval: Duration = 1.seconds,
    private val healthCheckInterval: Duration = 5.seconds,
    private val onBeforeBecomeLeader: suspend () -> Unit = {},
    private val onLeadershipAcquired: suspend () -> Unit,
    private val onLeadershipLost: suspend () -> Unit,
    private val scope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("leader-election")),
    private val ownsScope: Boolean = true,
) : LeadershipState {
    init {
        require(retryInterval.isPositive()) { "retryInterval must be positive" }
        require(healthCheckInterval.isPositive()) { "healthCheckInterval must be positive" }
    }

    private val logger = LoggerFactory.getLogger(LeaderElectionCoordinator::class.java)
    private val _state = MutableStateFlow(false)
    override val state: StateFlow<Boolean> = _state.asStateFlow()
    override val isLeader: Boolean
        get() = _state.value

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
                    leaderLock.release()
                }
                return false
            }
            logger.info("Acquired cluster leadership; invalidating caches and starting leader workers")
            onBeforeBecomeLeader()
            _state.value = true
            workersStarted = true
            try {
                onLeadershipAcquired()
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Throwable) {
                logger.error("Failed to start leader background workers; relinquishing leadership", ex)
                _state.value = false
                withContext(NonCancellable) {
                    try {
                        onLeadershipLost()
                    } catch (lostEx: Throwable) {
                        logger.error("Failed to stop leader workers after startup failure", lostEx)
                    } finally {
                        workersStarted = false
                        leaderLock.release()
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
                    if (_state.value || workersStarted) {
                        _state.value = false
                        try {
                            onLeadershipLost()
                        } catch (ex: Throwable) {
                            logger.error("Error stopping leader background workers during step-down", ex)
                        } finally {
                            workersStarted = false
                        }
                    }
                } finally {
                    leaderLock.release()
                }
            }
        }
    }
}
