package app.hononeko.miru.adapter

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either

/**
 * Port allowing inbound webhooks or admin triggers to nudge immediate active-session
 * reconciliation without depending on concrete runtime internals.
 */
fun interface SessionReconcileTrigger {
    suspend fun triggerSessionReconcile(serverId: String?): Either<MiruError, Unit>
}
