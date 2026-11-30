package app.hononeko.miru.leadership

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Exposes whether this Miru instance currently holds cluster leadership.
 */
interface LeadershipState {
    val isLeader: Boolean
    val state: StateFlow<Boolean>

    companion object {
        private val alwaysLeaderState: StateFlow<Boolean> = MutableStateFlow(true).asStateFlow()

        /** Default leadership state when leader election is disabled (single-instance mode). */
        val ALWAYS_LEADER: LeadershipState =
            object : LeadershipState {
                override val isLeader: Boolean = true
                override val state: StateFlow<Boolean> = alwaysLeaderState
            }
    }
}

/**
 * Mutual-exclusion lease primitive backed by a database advisory lock or test double.
 */
interface LeaderLock {
    suspend fun tryAcquire(): Boolean

    suspend fun verifyHeld(): Boolean

    suspend fun release()
}
