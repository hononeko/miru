package app.hononeko.miru.importer.port

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either

/**
 * Shared single-flight exclusion coordinator preventing concurrent **mutating** history import or
 * duplicate-reconciliation runs across Tautulli, Tracearr, Native Server, and Reconcile job
 * managers (ADR-005 §5).
 *
 * Read-only dry-run jobs and preview scans do not acquire this lock.
 */
class ImportOperationCoordinator {
    private val lock = Any()
    private var activeOperation: String? = null
    private var activeOwnerToken: String? = null

    /** Handle returned by [tryAcquire]; [release] is idempotent and owner-verified. */
    class Lease internal constructor(
        private val coordinator: ImportOperationCoordinator,
        private val ownerToken: String,
    ) : AutoCloseable {
        fun release() {
            coordinator.release(ownerToken)
        }

        override fun close() {
            release()
        }
    }

    fun tryAcquire(
        operationLabel: String,
        ownerToken: String,
    ): Either<MiruError.Conflict, Lease> =
        synchronized(lock) {
            val current = activeOperation
            if (current != null) {
                Either.Left(
                    MiruError.Conflict(
                        "Cannot start $operationLabel while $current is already running; " +
                            "wait for it to finish or cancel it first.",
                    ),
                )
            } else {
                activeOperation = operationLabel
                activeOwnerToken = ownerToken
                Either.Right(Lease(this, ownerToken))
            }
        }

    fun currentActiveOperation(): String? = synchronized(lock) { activeOperation }

    private fun release(ownerToken: String) {
        synchronized(lock) {
            if (activeOwnerToken == ownerToken) {
                activeOperation = null
                activeOwnerToken = null
            }
        }
    }
}
