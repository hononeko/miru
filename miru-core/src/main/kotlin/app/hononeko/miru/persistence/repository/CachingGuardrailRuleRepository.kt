package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.GuardrailRuleRecord
import app.hononeko.miru.persistence.model.GuardrailRuleType
import app.hononeko.miru.persistence.port.runAfterTransactionCommit
import arrow.core.Either

/**
 * Serves `guardrail_rules` lookups from an in-memory snapshot; the stream guardrail runner reads
 * the small rule set on every live session event and periodic tick.
 *
 * Every write delegates to [delegate] and invalidates the snapshot after commit.
 * Each method is spelled out (no `by` delegation) so a write added to [GuardrailRuleRepository]
 * fails to compile here instead of silently skipping invalidation.
 */
class CachingGuardrailRuleRepository(
    private val delegate: GuardrailRuleRepository,
    isCacheActive: () -> Boolean = { true },
) : GuardrailRuleRepository {
    private val snapshot = ReferenceTableSnapshot(isCacheActive) { delegate.findAll() }

    fun snapshotGeneration(): Long = snapshot.generation()

    /** Drops the cached guardrail rules snapshot (e.g. on leadership transitions). */
    fun invalidateCache() {
        snapshot.invalidate()
    }

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<GuardrailRuleRecord>> = snapshot.rows()

    override suspend fun findByRuleType(ruleType: GuardrailRuleType): Either<MiruError.PersistenceError, GuardrailRuleRecord?> =
        snapshot.rows().map { rules -> rules.firstOrNull { it.ruleType == ruleType } }

    override suspend fun upsert(record: GuardrailRuleRecord): Either<MiruError.PersistenceError, GuardrailRuleRecord> =
        try {
            val result = delegate.upsert(record)
            runAfterTransactionCommit(snapshot::invalidate)
            result
        } catch (t: Throwable) {
            snapshot.invalidate()
            throw t
        }

    override fun toString(): String = "CachingGuardrailRuleRepository($snapshot)"
}
