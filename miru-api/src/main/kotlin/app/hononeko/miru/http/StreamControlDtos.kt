package app.hononeko.miru.http

import app.hononeko.miru.persistence.model.GuardrailMode
import app.hononeko.miru.persistence.model.GuardrailRuleType
import app.hononeko.miru.persistence.model.TerminationAuditAction
import app.hononeko.miru.persistence.model.TerminationAuditSource
import app.hononeko.miru.service.GuardrailRuleItem
import app.hononeko.miru.service.GuardrailRulesListResult
import app.hononeko.miru.service.TerminateStreamResult
import app.hononeko.miru.service.TerminationAuditEntry
import app.hononeko.miru.service.TerminationAuditListResult
import app.hononeko.miru.service.UpdateGuardrailRuleCommand
import kotlinx.serialization.Serializable

@Serializable
data class TerminateStreamRequest(
    val reason: String? = null,
)

@Serializable
data class TerminateStreamResponse(
    val sessionId: String,
    val sessionKey: String,
    val reason: String,
    val auditEventId: String,
    val terminatedAtMs: Long,
)

@Serializable
data class GuardrailRuleDto(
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

@Serializable
data class GuardrailRulesResponse(
    val rules: List<GuardrailRuleDto>,
    val trackingIgnoredUserCount: Int = 0,
)

@Serializable
data class UpdateGuardrailRuleRequest(
    val mode: GuardrailMode,
    val threshold: Int? = null,
    val message: String? = null,
)

@Serializable
data class TerminationAuditEntryDto(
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

@Serializable
data class TerminationAuditListResponse(
    val items: List<TerminationAuditEntryDto>,
    val totalCount: Long,
    val limit: Int,
    val offset: Int,
)

fun TerminateStreamResult.toResponse(): TerminateStreamResponse =
    TerminateStreamResponse(
        sessionId = sessionId,
        sessionKey = sessionKey,
        reason = reason,
        auditEventId = auditEventId,
        terminatedAtMs = terminatedAtMs,
    )

fun GuardrailRuleItem.toDto(): GuardrailRuleDto =
    GuardrailRuleDto(
        ruleType = ruleType,
        mode = mode,
        threshold = threshold,
        thresholdUnit = thresholdUnit,
        message = message,
        defaultMessage = defaultMessage,
        isOverridden = isOverridden,
        updatedAtMs = updatedAtMs,
        updatedBy = updatedBy,
    )

fun GuardrailRulesListResult.toResponse(): GuardrailRulesResponse =
    GuardrailRulesResponse(
        rules = rules.map { it.toDto() },
        trackingIgnoredUserCount = trackingIgnoredUserCount,
    )

fun UpdateGuardrailRuleRequest.toCommand(): UpdateGuardrailRuleCommand =
    UpdateGuardrailRuleCommand(
        mode = mode,
        threshold = threshold,
        message = message,
    )

fun TerminationAuditEntry.toDto(): TerminationAuditEntryDto =
    TerminationAuditEntryDto(
        id = id,
        createdAtMs = createdAtMs,
        serverId = serverId,
        sessionId = sessionId,
        sessionKey = sessionKey,
        source = source,
        action = action,
        ruleType = ruleType,
        actorAccountId = actorAccountId,
        actorName = actorName,
        targetUserId = targetUserId,
        targetUsername = targetUsername,
        mediaRatingKey = mediaRatingKey,
        mediaTitle = mediaTitle,
        streamDecision = streamDecision,
        videoResolution = videoResolution,
        reason = reason,
        errorDetail = errorDetail,
    )

fun TerminationAuditListResult.toResponse(): TerminationAuditListResponse =
    TerminationAuditListResponse(
        items = items.map { it.toDto() },
        totalCount = totalCount,
        limit = limit,
        offset = offset,
    )
