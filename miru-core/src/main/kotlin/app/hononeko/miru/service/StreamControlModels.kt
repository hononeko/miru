package app.hononeko.miru.service

import app.hononeko.miru.persistence.model.GuardrailMode
import app.hononeko.miru.persistence.model.GuardrailRuleType
import app.hononeko.miru.persistence.model.TerminationAuditAction
import app.hononeko.miru.persistence.model.TerminationAuditSource

data class TerminateStreamResult(
    val sessionId: String,
    val sessionKey: String,
    val reason: String,
    val auditEventId: String,
    val terminatedAtMs: Long,
)

data class GuardrailRuleItem(
    val ruleType: GuardrailRuleType,
    val mode: GuardrailMode,
    val threshold: Int? = null,
    val thresholdUnit: String? = null,
    val message: String,
    val defaultMessage: String,
    val isOverridden: Boolean,
    val updatedAtMs: Long? = null,
    val updatedBy: String? = null,
)

data class GuardrailRulesListResult(
    val rules: List<GuardrailRuleItem>,
    val trackingIgnoredUserCount: Int = 0,
)

data class UpdateGuardrailRuleCommand(
    val mode: GuardrailMode,
    val threshold: Int? = null,
    val message: String? = null,
)

data class TerminationAuditEntry(
    val id: String,
    val createdAtMs: Long,
    val serverId: String? = null,
    val sessionId: String,
    val sessionKey: String? = null,
    val source: TerminationAuditSource,
    val action: TerminationAuditAction,
    val ruleType: GuardrailRuleType? = null,
    val actorAccountId: String? = null,
    val actorName: String,
    val targetUserId: String? = null,
    val targetUsername: String? = null,
    val mediaRatingKey: String? = null,
    val mediaTitle: String,
    val streamDecision: String? = null,
    val videoResolution: String? = null,
    val reason: String,
    val errorDetail: String? = null,
)

data class TerminationAuditListResult(
    val items: List<TerminationAuditEntry>,
    val totalCount: Long,
    val limit: Int,
    val offset: Int,
)
