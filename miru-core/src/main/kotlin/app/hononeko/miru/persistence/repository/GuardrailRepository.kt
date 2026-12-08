package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.GuardrailRuleRecord
import app.hononeko.miru.persistence.model.GuardrailRuleType
import app.hononeko.miru.persistence.model.StreamTerminationAuditRecord
import app.hononeko.miru.persistence.model.TerminationAuditFilter
import app.hononeko.miru.persistence.model.TerminationAuditPage
import arrow.core.Either

interface GuardrailRuleRepository {
    suspend fun findAll(): Either<MiruError.PersistenceError, List<GuardrailRuleRecord>>

    suspend fun findByRuleType(ruleType: GuardrailRuleType): Either<MiruError.PersistenceError, GuardrailRuleRecord?>

    suspend fun upsert(record: GuardrailRuleRecord): Either<MiruError.PersistenceError, GuardrailRuleRecord>
}

interface StreamTerminationAuditRepository {
    suspend fun insert(record: StreamTerminationAuditRecord): Either<MiruError.PersistenceError, StreamTerminationAuditRecord>

    suspend fun insertIfAbsent(record: StreamTerminationAuditRecord): Either<MiruError.PersistenceError, Boolean>

    suspend fun existsByIdempotencyKey(idempotencyKey: String): Either<MiruError.PersistenceError, Boolean>

    suspend fun query(
        filter: TerminationAuditFilter = TerminationAuditFilter(),
    ): Either<MiruError.PersistenceError, TerminationAuditPage>
}
