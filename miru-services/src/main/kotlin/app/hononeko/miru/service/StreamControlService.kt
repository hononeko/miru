package app.hononeko.miru.service

import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.ViewerIdentity
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.config.GuardrailsConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.ActiveSessionKey
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.GuardrailMode
import app.hononeko.miru.persistence.model.GuardrailRuleRecord
import app.hononeko.miru.persistence.model.GuardrailRuleType
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.StreamTerminationAuditRecord
import app.hononeko.miru.persistence.model.TerminationAuditAction
import app.hononeko.miru.persistence.model.TerminationAuditFilter
import app.hononeko.miru.persistence.model.TerminationAuditSource
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.GuardrailRuleRepository
import app.hononeko.miru.persistence.repository.StreamTerminationAuditRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.WebhookEvent
import app.hononeko.miru.webhook.toWebhookSessionPayload
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import arrow.core.raise.ensureNotNull
import app.hononeko.miru.domain.logging.kv
import org.slf4j.LoggerFactory
import java.util.UUID
import app.hononeko.miru.identity.ViewerIdentityResolver

private const val MAX_SESSION_ID_LENGTH = 256
private const val MAX_AUDIT_LIMIT = 100
private const val ASCII_SPACE = 0x20
private const val ASCII_DEL = 0x7F

internal fun formatAuditMediaTitle(media: MediaMetadataRecord): String {
    val baseTitle = media.title.ifBlank { "Unknown" }
    if (media.mediaType.equals("episode", ignoreCase = true) && !media.grandparentTitle.isNullOrBlank()) {
        val seasonCode = media.parentIndex?.let { "S${it.toString().padStart(2, '0')}" }
        val episodeCode = media.mediaIndex?.let { "E${it.toString().padStart(2, '0')}" }
        val code = listOfNotNull(seasonCode, episodeCode).joinToString("")
        return if (code.isNotEmpty()) "${media.grandparentTitle} — $code · $baseTitle" else "${media.grandparentTitle} — $baseTitle"
    }
    if (media.mediaType.equals("track", ignoreCase = true) && !media.grandparentTitle.isNullOrBlank()) {
        return "${media.grandparentTitle} — $baseTitle"
    }
    return baseTitle
}

/**
 * Coordinates manual admin stream termination, automated guardrail rule configuration/evaluation,
 * and persistent audit logging.
 */
class StreamControlService(
    private val adapterResolver: ServerAdapterResolver,
    private val activeSessionRepository: ActiveSessionRepository,
    private val userRepository: UserRepository,
    private val guardrailRuleRepository: GuardrailRuleRepository,
    private val auditRepository: StreamTerminationAuditRepository,
    private val guardrailsConfig: GuardrailsConfig = GuardrailsConfig(),
    private val evaluator: StreamGuardrailEvaluator = StreamGuardrailEvaluator(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    /** Names the users in the audit by their account's name, like the rest of Miru does. */
    private val authAccountRepository: AuthAccountRepository? = null,
    private val webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
    private val trackingIgnoredUsersProvider: suspend () -> Either<MiruError.PersistenceError, List<UserRecord>> =
        { userRepository.findAllTrackingIgnored() },
) {
    constructor(
        adapter: MediaServerAdapter,
        activeSessionRepository: ActiveSessionRepository,
        userRepository: UserRepository,
        guardrailRuleRepository: GuardrailRuleRepository,
        auditRepository: StreamTerminationAuditRepository,
        guardrailsConfig: GuardrailsConfig = GuardrailsConfig(),
        evaluator: StreamGuardrailEvaluator = StreamGuardrailEvaluator(),
        clock: () -> Long = System::currentTimeMillis,
        idGenerator: () -> String = { UUID.randomUUID().toString() },
        authAccountRepository: AuthAccountRepository? = null,
        webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
    ) : this(
        adapterResolver = ServerAdapterResolver.single(adapter),
        activeSessionRepository = activeSessionRepository,
        userRepository = userRepository,
        guardrailRuleRepository = guardrailRuleRepository,
        auditRepository = auditRepository,
        guardrailsConfig = guardrailsConfig,
        evaluator = evaluator,
        clock = clock,
        idGenerator = idGenerator,
        authAccountRepository = authAccountRepository,
        webhookEmitter = webhookEmitter,
    )
    private val logger = LoggerFactory.getLogger(StreamControlService::class.java)

    suspend fun terminateStream(
        principal: MiruPrincipal,
        sessionId: String,
        reason: String?,
        serverId: String? = null,
    ): Either<MiruError, TerminateStreamResult> =
        either {
            principal.requireAdmin().bind()
            val trimmedSessionId = validateSessionId(sessionId).bind()
            val normalizedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() }
            val effectiveReason =
                if (reason == null) {
                    DEFAULT_MANUAL_TERMINATION_REASON
                } else {
                    ensure(reason.none { it.code < ASCII_SPACE || it.code == ASCII_DEL }) {
                        MiruError.ValidationError(
                            message = "Invalid reason",
                            fieldErrors =
                                mapOf(
                                    "reason" to
                                        "must be at most ${GuardrailsConfig.MAX_MESSAGE_LENGTH} " +
                                        "characters without control characters",
                                ),
                        )
                    }
                    reason
                        .trim()
                        .takeIf { it.isNotEmpty() }
                        ?.let { validateTextField(it, "reason").bind() }
                        ?: DEFAULT_MANUAL_TERMINATION_REASON
                }

            val sessions =
                activeSessionRepository
                    .findAll()
                    .bind()
                    .filter { normalizedServerId == null || it.serverId == normalizedServerId }
            val matchingBySessionId = sessions.filter { it.sessionId == trimmedSessionId }
            val matchingSessions =
                matchingBySessionId.ifEmpty { sessions.filter { it.sessionKey == trimmedSessionId } }
            val session =
                when {
                    matchingSessions.isEmpty() ->
                        raise(MiruError.NotFound(resource = "Stream session", id = trimmedSessionId))

                    matchingSessions.size == 1 ->
                        matchingSessions.single()

                    matchingBySessionId.size == matchingSessions.size &&
                        matchingSessions.all { it.serverId == matchingSessions.first().serverId } ->
                        // Multiple clients sharing a single upstream session handle on the same server
                        // (e.g. Dispatcharr multi-client catch-up/timeshift): terminating stops that session.
                        matchingSessions.first()

                    else ->
                        raise(
                            MiruError.Conflict(
                                message = "Multiple active sessions match '$trimmedSessionId'; specify serverId",
                            ),
                        )
                }

            val capabilities = adapterResolver.capabilitiesForServer(session.serverId)
            ensure(capabilities.supportsTermination) {
                MiruError.Conflict(TERMINATION_NOT_SUPPORTED_MESSAGE)
            }

            val outcome = terminateOnServer(session, effectiveReason)
            val targetUsername = shownNamesOf(listOf(session.userId))[session.userId]
            val audit =
                session.toAuditRecord(
                    source = TerminationAuditSource.MANUAL,
                    outcome = outcome,
                    actorName = principal.username,
                    targetUsername = targetUsername,
                    reason = effectiveReason,
                ).copy(actorAccountId = principal.accountId)
            insertAudit(audit)

            outcome
                .onLeft { error ->
                    logger.warn(
                        "Admin stream termination failed {} {} {} {} {}",
                        kv("event", "stream_terminate_failed"),
                        kv("actor", principal.username),
                        kv("sessionId", audit.sessionId),
                        kv("targetUser", targetUsername ?: session.userId),
                        kv("reason", error.message),
                    )
                    webhookEmitter.emit(
                        WebhookEvent.StreamTerminateFailed(
                            serverId = session.serverId,
                            userId = session.userId,
                            sessionKey = session.sessionKey,
                            ratingKey = session.media.ratingKey,
                            session = session.toWebhookSessionPayload(),
                            reason = effectiveReason,
                            source = TerminationAuditSource.MANUAL,
                            actorName = principal.username,
                            errorMessage = error.message,
                            timestampMs = audit.createdAtMs,
                        ),
                    )
                }.bind()

            logger.info(
                "Admin terminated active stream {} {} {} {} {}",
                kv("event", "stream_terminated"),
                kv("actor", principal.username),
                kv("sessionId", audit.sessionId),
                kv("targetUser", targetUsername ?: session.userId),
                kv("mediaTitle", audit.mediaTitle),
            )

            webhookEmitter.emit(
                WebhookEvent.StreamTerminated.fromSession(
                    session = session,
                    reason = effectiveReason,
                    source = TerminationAuditSource.MANUAL,
                    actorName = principal.username,
                    timestampMs = audit.createdAtMs,
                ),
            )

            TerminateStreamResult(
                sessionId = audit.sessionId,
                sessionKey = session.sessionKey,
                reason = effectiveReason,
                auditEventId = audit.id,
                terminatedAtMs = audit.createdAtMs,
            )
        }

    suspend fun listGuardrails(principal: MiruPrincipal): Either<MiruError, GuardrailRulesListResult> =
        either {
            principal.requireAdmin().bind()
            val storedByType = guardrailRuleRepository.findAll().bind().associateBy { it.ruleType }
            val trackingIgnoredUserCount = countVisibleTrackingIgnoredUsers().bind()
            GuardrailRulesListResult(
                rules = GuardrailRuleType.entries.map { type -> buildRuleDto(type, storedByType[type]) },
                trackingIgnoredUserCount = trackingIgnoredUserCount,
            )
        }

    /**
     * Counts media-server profiles with `trackingIgnored = true` using the exact same visibility
     * predicate as `StreamsAndUsersService.listUsers` (linked to a Miru account, or active on a
     * server supporting viewer identity) so `/admin#guardrails` matches `/users?tracking=ignored`.
     */
    private suspend fun countVisibleTrackingIgnoredUsers(): Either<MiruError, Int> =
        either {
            val ignoredUsers = trackingIgnoredUsersProvider().bind()
            if (ignoredUsers.isEmpty()) return@either 0
            val linksByMediaUser = authAccountRepository?.findAllMediaUserLinks()?.bind().orEmpty()
            val identitySupportedByServer = HashMap<String, Boolean>()
            ignoredUsers.count { user ->
                if (user.id in linksByMediaUser) {
                    true
                } else if (user.isDeactivated || ViewerIdentity.isAnonymousStorageId(user.externalUserId)) {
                    false
                } else {
                    identitySupportedByServer.getOrPut(user.serverId) {
                        adapterResolver.capabilitiesForServer(user.serverId).supportsUserIdentity
                    }
                }
            }
        }

    suspend fun updateGuardrail(
        principal: MiruPrincipal,
        ruleTypeRaw: String,
        request: UpdateGuardrailRuleCommand,
    ): Either<MiruError, GuardrailRuleItem> =
        either {
            principal.requireAdmin().bind()
            val ruleType = parseRuleType(ruleTypeRaw).bind()
            val currentStored = guardrailRuleRepository.findByRuleType(ruleType).bind()
            val defaultRule = defaultRuleFor(ruleType)
            val fallbackThreshold = currentStored?.thresholdInt ?: defaultRule.threshold
            val validatedThreshold = validateThreshold(ruleType, request.threshold, fallbackThreshold).bind()
            val effectiveMessage =
                if (request.message == null) {
                    defaultRule.message
                } else {
                    ensure(request.message.none { it.code < ASCII_SPACE || it.code == ASCII_DEL }) {
                        MiruError.ValidationError(
                            message = "Invalid message",
                            fieldErrors =
                                mapOf(
                                    "message" to
                                        "must be at most ${GuardrailsConfig.MAX_MESSAGE_LENGTH} " +
                                        "characters without control characters",
                                ),
                        )
                    }
                    request.message
                        .trim()
                        .takeIf { it.isNotEmpty() }
                        ?.let { validateTextField(it, "message").bind() }
                        ?: defaultRule.message
                }

            val nowMs = clock()
            val saved =
                guardrailRuleRepository
                    .upsert(
                        GuardrailRuleRecord(
                            ruleType = ruleType,
                            mode = request.mode,
                            thresholdInt = validatedThreshold,
                            message = effectiveMessage,
                            updatedAtMs = nowMs,
                            updatedBy = principal.username,
                        ),
                    ).bind()

            logger.info(
                "Updated stream guardrail {} {} {} {}",
                kv("event", "guardrail_updated"),
                kv("actor", principal.username),
                kv("rule", ruleType.name),
                kv("mode", request.mode.name),
            )

            buildRuleDto(ruleType, saved)
        }

    suspend fun listAuditLog(
        principal: MiruPrincipal,
        filter: TerminationAuditFilter,
    ): Either<MiruError, TerminationAuditListResult> =
        either {
            principal.requireAdmin().bind()
            ensure(filter.limit in 1..MAX_AUDIT_LIMIT) {
                MiruError.ValidationError(
                    message = "Invalid audit page limit",
                    fieldErrors = mapOf("limit" to "must be between 1 and $MAX_AUDIT_LIMIT"),
                )
            }
            ensure(filter.offset >= 0) {
                MiruError.ValidationError(
                    message = "Invalid audit page offset",
                    fieldErrors = mapOf("offset" to "must be >= 0"),
                )
            }
            val page = auditRepository.query(filter).bind()
            TerminationAuditListResult(
                items = page.items.map { it.toDto() },
                totalCount = page.totalCount,
                limit = page.limit,
                offset = page.offset,
            )
        }

    suspend fun evaluateActiveSessions(sessions: List<ActiveSessionRecord>) {
        val storedByType =
            guardrailRuleRepository.findAll().fold(
                ifLeft = { error ->
                    logger.warn("Skipping guardrail evaluation; failed loading rules: {}", error.message)
                    return
                },
                ifRight = { rows -> rows.associateBy { it.ruleType } },
            )
        val effectiveRules =
            GuardrailRuleType.entries.associateWith { type ->
                val stored = storedByType[type]
                val defaults = defaultRuleFor(type)
                EffectiveGuardrailRule(
                    ruleType = type,
                    mode = stored?.mode ?: defaults.mode,
                    threshold = stored?.thresholdInt ?: defaults.threshold,
                    message = stored?.message ?: defaults.message,
                )
            }

        val decisions = evaluator.evaluate(sessions, effectiveRules, clock())
        if (decisions.isEmpty()) return

        val namesByUserId = shownNamesOf(decisions.map { it.session.userId }.distinct())
        for (decision in decisions) {
            executeGuardrailDecision(decision, namesByUserId[decision.session.userId])
        }
    }

    /** The names the audit records for these media users; a lookup that fails leaves them unnamed. */
    private suspend fun shownNamesOf(mediaUserIds: List<String>): Map<String, String> =
        ViewerIdentityResolver
            .resolveShownNames(userRepository, authAccountRepository, mediaUserIds)
            .getOrNull()
            .orEmpty()

    suspend fun onSessionStopped(key: ActiveSessionKey) {
        evaluator.onSessionStopped(key)
    }

    private suspend fun executeGuardrailDecision(
        decision: GuardrailDecision,
        targetUsername: String?,
    ) {
        val session = decision.session
        val capabilities = adapterResolver.capabilitiesForServer(session.serverId)
        if (decision.ruleType == GuardrailRuleType.CONCURRENT_STREAMS) {
            val isAnonymousViewer =
                !capabilities.supportsUserIdentity ||
                    userRepository
                        .findById(session.userId)
                        .getOrNull()
                        ?.let { ViewerIdentity.isAnonymousStorageId(it.externalUserId) } == true
            if (isAnonymousViewer) {
                logger.debug(
                    "Skipping concurrent-stream guardrail for session without viewer identity {} {} {}",
                    kv("rule", decision.ruleType.name),
                    kv("serverId", session.serverId),
                    kv("sessionKey", session.sessionKey),
                )
                return
            }
        }
        if (decision.mode == GuardrailMode.ENFORCE && !capabilities.supportsTermination) {
            logger.debug(
                "Skipping guardrail termination for server that does not support stream termination {} {} {}",
                kv("rule", decision.ruleType.name),
                kv("serverId", session.serverId),
                kv("sessionKey", session.sessionKey),
            )
            return
        }
        val terminatedKey = guardrailIdempotencyKey(decision.ruleType, session, TerminationAuditAction.TERMINATED)
        if (decision.mode == GuardrailMode.ENFORCE &&
            auditRepository.existsByIdempotencyKey(terminatedKey).getOrNull() == true
        ) {
            logger.debug(
                "Skipping guardrail enforcement already recorded elsewhere {} {} {}",
                kv("rule", decision.ruleType.name),
                kv("serverId", session.serverId),
                kv("sessionKey", session.sessionKey),
            )
            return
        }

        val outcome =
            if (decision.mode == GuardrailMode.ENFORCE) terminateOnServer(session, decision.reason) else null
        if (outcome is Either.Left &&
            decision.mode == GuardrailMode.ENFORCE &&
            auditRepository.existsByIdempotencyKey(terminatedKey).getOrNull() == true
        ) {
            logger.debug(
                "Skipping failed guardrail audit because session was terminated elsewhere {} {} {}",
                kv("rule", decision.ruleType.name),
                kv("serverId", session.serverId),
                kv("sessionKey", session.sessionKey),
            )
            return
        }

        val action = outcome.toAuditAction()
        val audit =
            session.toAuditRecord(
                source = TerminationAuditSource.GUARDRAIL,
                outcome = outcome,
                actorName = guardrailActorName(decision.ruleType),
                targetUsername = targetUsername,
                reason = decision.reason,
                idempotencyKey = guardrailIdempotencyKey(decision.ruleType, session, action),
            ).copy(ruleType = decision.ruleType)

        if (!insertAuditIfAbsent(audit)) {
            logger.debug(
                "Skipping duplicate guardrail audit entry {} {} {}",
                kv("rule", decision.ruleType.name),
                kv("action", audit.action.name),
                kv("sessionId", audit.sessionId),
            )
            return
        }

        logGuardrailOutcome(decision, session, audit, outcome, targetUsername)
        emitGuardrailWebhook(decision, session, audit, outcome)
    }

    private fun logGuardrailOutcome(
        decision: GuardrailDecision,
        session: ActiveSessionRecord,
        audit: StreamTerminationAuditRecord,
        outcome: Either<MiruError, Unit>?,
        targetUsername: String?,
    ) {
        when (outcome) {
            null ->
                logger.warn(
                    "Guardrail dry-run warning {} {} {} {} {}",
                    kv("event", "guardrail_warn"),
                    kv("rule", decision.ruleType.name),
                    kv("sessionId", audit.sessionId),
                    kv("targetUser", targetUsername ?: session.userId),
                    kv("mediaTitle", audit.mediaTitle),
                )

            is Either.Left ->
                logger.warn(
                    "Guardrail stream termination failed {} {} {} {} {}",
                    kv("event", "guardrail_terminate_failed"),
                    kv("rule", decision.ruleType.name),
                    kv("sessionId", audit.sessionId),
                    kv("targetUser", targetUsername ?: session.userId),
                    kv("reason", outcome.value.message),
                )

            is Either.Right ->
                logger.info(
                    "Guardrail terminated active stream {} {} {} {} {}",
                    kv("event", "guardrail_terminated"),
                    kv("rule", decision.ruleType.name),
                    kv("sessionId", audit.sessionId),
                    kv("targetUser", targetUsername ?: session.userId),
                    kv("mediaTitle", audit.mediaTitle),
                )
        }
    }

    private fun emitGuardrailWebhook(
        decision: GuardrailDecision,
        session: ActiveSessionRecord,
        audit: StreamTerminationAuditRecord,
        outcome: Either<MiruError, Unit>?,
    ) {
        when (audit.action) {
            TerminationAuditAction.TERMINATED ->
                webhookEmitter.emit(
                    WebhookEvent.StreamTerminated.fromSession(
                        session = session,
                        reason = decision.reason,
                        source = TerminationAuditSource.GUARDRAIL,
                        ruleType = decision.ruleType,
                        actorName = audit.actorName,
                        timestampMs = audit.createdAtMs,
                    ),
                )

            TerminationAuditAction.WARNED ->
                webhookEmitter.emit(
                    WebhookEvent.GuardrailWarned(
                        serverId = session.serverId,
                        userId = session.userId,
                        sessionKey = session.sessionKey,
                        ratingKey = session.media.ratingKey,
                        session = session.toWebhookSessionPayload(),
                        ruleType = decision.ruleType,
                        reason = decision.reason,
                        actorName = audit.actorName,
                        timestampMs = audit.createdAtMs,
                    ),
                )

            TerminationAuditAction.TERMINATE_FAILED ->
                webhookEmitter.emit(
                    WebhookEvent.StreamTerminateFailed(
                        serverId = session.serverId,
                        userId = session.userId,
                        sessionKey = session.sessionKey,
                        ratingKey = session.media.ratingKey,
                        session = session.toWebhookSessionPayload(),
                        reason = decision.reason,
                        source = TerminationAuditSource.GUARDRAIL,
                        ruleType = decision.ruleType,
                        actorName = audit.actorName,
                        errorMessage = (outcome as? Either.Left)?.value?.message ?: "Stream termination failed",
                        timestampMs = audit.createdAtMs,
                    ),
                )
        }
    }

    /** Asks the media server to terminate [session], which takes only its own session ID for that. */
    private suspend fun terminateOnServer(
        session: ActiveSessionRecord,
        reason: String,
    ): Either<MiruError, Unit> =
        either {
            ensure(adapterResolver.capabilitiesForServer(session.serverId).supportsTermination) {
                MiruError.Conflict(TERMINATION_NOT_SUPPORTED_MESSAGE)
            }
            val sessionId =
                ensureNotNull(session.sessionId?.takeIf { it.isNotBlank() }) {
                    MiruError.Conflict("The media server has not reported a session ID for this stream, so it cannot be stopped")
                }
            val targetAdapter =
                adapterResolver.adapterForServer(session.serverId)
                    ?: raise(MiruError.UpstreamUnavailable("server", "No active adapter for server '${session.serverId}'"))
            val control =
                targetAdapter.sessionControl
                    ?: raise(MiruError.Conflict(TERMINATION_NOT_SUPPORTED_MESSAGE))
            control.terminateSession(sessionId, reason).bind()
        }

    /** [outcome] is null for a dry run, which does not ask the media server for anything. */
    private fun ActiveSessionRecord.toAuditRecord(
        source: TerminationAuditSource,
        outcome: Either<MiruError, Unit>?,
        actorName: String,
        targetUsername: String?,
        reason: String,
        idempotencyKey: String? = null,
    ): StreamTerminationAuditRecord =
        StreamTerminationAuditRecord(
            id = idGenerator(),
            createdAtMs = clock(),
            serverId = serverId,
            sessionId = sessionId?.takeIf { it.isNotBlank() } ?: sessionKey,
            sessionKey = sessionKey,
            source = source,
            action = outcome.toAuditAction(),
            actorName = actorName,
            targetUserId = userId,
            targetUsername = targetUsername,
            mediaRatingKey = media.ratingKey,
            mediaTitle = formatAuditMediaTitle(media),
            streamDecision = streamTech.streamDecision,
            videoResolution = streamTech.videoResolution,
            reason = reason,
            errorDetail = outcome?.leftOrNull()?.message,
            idempotencyKey = idempotencyKey,
        )

    private fun Either<MiruError, Unit>?.toAuditAction(): TerminationAuditAction =
        when (this) {
            null -> TerminationAuditAction.WARNED
            is Either.Left -> TerminationAuditAction.TERMINATE_FAILED
            is Either.Right -> TerminationAuditAction.TERMINATED
        }

    private fun guardrailIdempotencyKey(
        ruleType: GuardrailRuleType,
        session: ActiveSessionRecord,
        action: TerminationAuditAction,
    ): String =
        "guardrail:${ruleType.name}:${session.serverId}:${session.sessionKey}:${session.media.ratingKey}:${session.startedAtMs}:${action.name}"

    /** Never fails the caller: by now the media server has already been asked, and its answer is what counts. */
    private suspend fun insertAudit(record: StreamTerminationAuditRecord) {
        auditRepository.insert(record).onLeft { error ->
            logger.error(
                "Failed to persist stream termination audit entry {} {} {} {}",
                kv("event", "termination_audit_failed"),
                kv("action", record.action.name),
                kv("sessionId", record.sessionId),
                kv("reason", error.message),
            )
        }
    }

    private suspend fun insertAuditIfAbsent(record: StreamTerminationAuditRecord): Boolean =
        auditRepository.insertIfAbsent(record).fold(
            ifLeft = { error ->
                logger.error(
                    "Failed to persist stream termination audit entry {} {} {} {}",
                    kv("event", "termination_audit_failed"),
                    kv("action", record.action.name),
                    kv("sessionId", record.sessionId),
                    kv("reason", error.message),
                )
                true
            },
            ifRight = { inserted -> inserted },
        )

    private fun buildRuleDto(
        ruleType: GuardrailRuleType,
        stored: GuardrailRuleRecord?,
    ): GuardrailRuleItem {
        val defaults = defaultRuleFor(ruleType)
        val thresholdUnit =
            when (ruleType) {
                GuardrailRuleType.TRANSCODE_4K -> null
                GuardrailRuleType.PAUSED_TIMEOUT -> "minutes"
                GuardrailRuleType.CONCURRENT_STREAMS -> "streams"
            }
        return GuardrailRuleItem(
            ruleType = ruleType,
            mode = stored?.mode ?: defaults.mode,
            threshold = stored?.thresholdInt ?: defaults.threshold,
            thresholdUnit = thresholdUnit,
            message = stored?.message ?: defaults.message,
            defaultMessage = defaults.message,
            isOverridden = stored != null,
            updatedAtMs = stored?.updatedAtMs,
            updatedBy = stored?.updatedBy,
        )
    }

    private fun defaultRuleFor(ruleType: GuardrailRuleType): EffectiveGuardrailRule =
        when (ruleType) {
            GuardrailRuleType.TRANSCODE_4K ->
                EffectiveGuardrailRule(
                    ruleType = ruleType,
                    mode = guardrailsConfig.transcode4kMode,
                    threshold = null,
                    message = guardrailsConfig.transcode4kMessage,
                )

            GuardrailRuleType.PAUSED_TIMEOUT ->
                EffectiveGuardrailRule(
                    ruleType = ruleType,
                    mode = guardrailsConfig.pausedTimeoutMode,
                    threshold = guardrailsConfig.pausedTimeoutMinutes,
                    message = guardrailsConfig.pausedTimeoutMessage,
                )

            GuardrailRuleType.CONCURRENT_STREAMS ->
                EffectiveGuardrailRule(
                    ruleType = ruleType,
                    mode = guardrailsConfig.concurrentStreamsMode,
                    threshold = guardrailsConfig.concurrentStreamsMax,
                    message = guardrailsConfig.concurrentStreamsMessage,
                )
        }

    private fun parseRuleType(raw: String): Either<MiruError.ValidationError, GuardrailRuleType> =
        either {
            val trimmed = raw.trim()
            GuardrailRuleType.entries.firstOrNull { it.name.equals(trimmed, ignoreCase = true) }
                ?: raise(
                    MiruError.ValidationError(
                        message = "Unknown guardrail rule '$raw'",
                        fieldErrors = mapOf("ruleType" to "must be one of ${GuardrailRuleType.entries.joinToString()}"),
                    ),
                )
        }

    private fun validateThreshold(
        ruleType: GuardrailRuleType,
        requested: Int?,
        fallback: Int?,
    ): Either<MiruError.ValidationError, Int?> =
        either {
            when (ruleType) {
                GuardrailRuleType.TRANSCODE_4K -> {
                    ensure(requested == null) {
                        MiruError.ValidationError(
                            message = "Threshold is not applicable for TRANSCODE_4K",
                            fieldErrors = mapOf("threshold" to "must be omitted or null for TRANSCODE_4K"),
                        )
                    }
                    null
                }

                GuardrailRuleType.PAUSED_TIMEOUT -> {
                    val value = requested ?: fallback ?: GuardrailsConfig.DEFAULT_PAUSED_TIMEOUT_MINUTES
                    ensure(
                        value in GuardrailsConfig.MIN_PAUSED_TIMEOUT_MINUTES..GuardrailsConfig.MAX_PAUSED_TIMEOUT_MINUTES,
                    ) {
                        MiruError.ValidationError(
                            message = "Invalid paused timeout threshold",
                            fieldErrors =
                                mapOf(
                                    "threshold" to
                                        "must be between ${GuardrailsConfig.MIN_PAUSED_TIMEOUT_MINUTES} " +
                                        "and ${GuardrailsConfig.MAX_PAUSED_TIMEOUT_MINUTES} minutes",
                                ),
                        )
                    }
                    value
                }

                GuardrailRuleType.CONCURRENT_STREAMS -> {
                    val value = requested ?: fallback ?: GuardrailsConfig.DEFAULT_CONCURRENT_STREAMS_MAX
                    ensure(
                        value in GuardrailsConfig.MIN_CONCURRENT_STREAMS_MAX..GuardrailsConfig.MAX_CONCURRENT_STREAMS_MAX,
                    ) {
                        MiruError.ValidationError(
                            message = "Invalid concurrent streams threshold",
                            fieldErrors =
                                mapOf(
                                    "threshold" to
                                        "must be between ${GuardrailsConfig.MIN_CONCURRENT_STREAMS_MAX} " +
                                        "and ${GuardrailsConfig.MAX_CONCURRENT_STREAMS_MAX} streams",
                                ),
                        )
                    }
                    value
                }
            }
        }

    private fun validateSessionId(raw: String): Either<MiruError.ValidationError, String> =
        either {
            val trimmed = raw.trim()
            ensure(
                trimmed.isNotEmpty() &&
                    trimmed.length <= MAX_SESSION_ID_LENGTH &&
                    raw.none { it.code < ASCII_SPACE || it.code == ASCII_DEL },
            ) {
                MiruError.ValidationError(
                    message = "Invalid stream session identifier",
                    fieldErrors = mapOf("sessionId" to "must be 1..$MAX_SESSION_ID_LENGTH characters without control characters"),
                )
            }
            trimmed
        }

    private fun validateTextField(
        trimmed: String,
        field: String,
    ): Either<MiruError.ValidationError, String> =
        either {
            ensure(
                trimmed.length <= GuardrailsConfig.MAX_MESSAGE_LENGTH &&
                    trimmed.none { it.code < ASCII_SPACE || it.code == ASCII_DEL },
            ) {
                MiruError.ValidationError(
                    message = "Invalid $field",
                    fieldErrors =
                        mapOf(
                            field to "must be at most ${GuardrailsConfig.MAX_MESSAGE_LENGTH} characters without control characters",
                        ),
                )
            }
            trimmed
        }

    private fun guardrailActorName(ruleType: GuardrailRuleType): String =
        when (ruleType) {
            GuardrailRuleType.TRANSCODE_4K -> "Guardrail: 4K Transcode"
            GuardrailRuleType.PAUSED_TIMEOUT -> "Guardrail: Paused Timeout"
            GuardrailRuleType.CONCURRENT_STREAMS -> "Guardrail: Concurrent Streams"
        }

    private fun StreamTerminationAuditRecord.toDto(): TerminationAuditEntry =
        TerminationAuditEntry(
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

    companion object {
        const val DEFAULT_MANUAL_TERMINATION_REASON = "Stream terminated by administrator"
        const val TERMINATION_NOT_SUPPORTED_MESSAGE = "This media server does not support remote stream termination"
    }
}
