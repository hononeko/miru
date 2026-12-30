package app.hononeko.miru.service

import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalInputValidation
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamAuthReason
import app.hononeko.miru.persistence.model.MediaRequestSourceStatusRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.MediaGraphReadRepository
import app.hononeko.miru.persistence.repository.MediaRequestRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.requests.CanonicalMediaRequest
import app.hononeko.miru.requests.CanonicalRequestDecision
import app.hononeko.miru.requests.CanonicalRequestDecisionKind
import app.hononeko.miru.requests.CanonicalRequestDecisionOutcome
import app.hononeko.miru.requests.CanonicalRequestProvider
import app.hononeko.miru.requests.CanonicalRequestSourceRegistry
import app.hononeko.miru.requests.CanonicalRequestStatus
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.util.UUID

private const val MAX_TRIAGE_REASON_LENGTH = 500

/**
 * Provider-agnostic admin triage command service dispatching outbound [CanonicalRequestDecision]
 * actions (approve, decline, retry, cancel) through [CanonicalRequestSourceRegistry], refreshing
 * `media_requests_cache` immediately, invalidating analytics caches, and accurately classifying
 * [UpstreamAuthReason.INSUFFICIENT_SCOPE] (`READ_ONLY`) vs [UpstreamAuthReason.INVALID_CREDENTIALS]
 * (`UNAVAILABLE`) on `media_request_source_status` (MRU-324).
 */
class MediaRequestTriageService(
    private val sourceRegistry: CanonicalRequestSourceRegistry,
    private val mediaRequestRepository: MediaRequestRepository,
    private val mediaGraphReadRepository: MediaGraphReadRepository,
    private val userRepository: UserRepository,
    private val authAccountRepository: AuthAccountRepository,
    private val queryService: MediaRequestQueryService,
    private val onMutationCompleted: () -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val allowTriageByConfig: Boolean = true,
) {
    suspend fun applyDecision(
        principal: MiruPrincipal,
        requestId: String,
        kind: CanonicalRequestDecisionKind,
        reason: String? = null,
    ): Either<MiruError, MediaRequestItem> =
        either {
            principal.requireAdmin().bind()
            val normalizedId = requestId.trim()
            ensure(normalizedId.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid request id",
                    fieldErrors = mapOf("id" to "must not be blank"),
                )
            }
            val validatedReason =
                CanonicalInputValidation
                    .validateOptionalText(
                        rawText = reason,
                        fieldName = "reason",
                        maxLength = MAX_TRIAGE_REASON_LENGTH,
                    ).bind()

            val existing =
                mediaRequestRepository.findById(normalizedId).bind()
                    ?: raise(MiruError.NotFound("Media request", normalizedId))
            val provider =
                sourceRegistry.findSource(existing.sourceType, existing.sourceInstanceId).bind()
                    ?: raise(
                        MiruError.Conflict(
                            "Request source '${existing.sourceType}' is not currently configured",
                        ),
                    )
            ensure(kind in provider.capabilities.supportedDecisions) {
                MiruError.Conflict(
                    "Request source '${provider.source.displayName}' does not support '${kind.wireValue}'",
                )
            }
            ensure(allowTriageByConfig && provider.isTriageAllowed) {
                MiruError.Conflict(
                    "Inline request triage is disabled by server configuration (MEDIA_REQUESTS_ALLOW_TRIAGE=false)",
                )
            }
            val sourceSettings =
                if (provider.source.serverId != null) {
                    mediaRequestRepository
                        .findSourceSettings(existing.sourceType, existing.sourceInstanceId)
                        .bind()
                } else {
                    null
                }
            val isSourceEnabled =
                if (provider.source.serverId != null) {
                    sourceSettings?.syncEnabled != false && provider.isEnabled
                } else {
                    provider.isEnabled
                }
            ensure(isSourceEnabled) {
                MiruError.Conflict(
                    "Media requests are disabled for '${provider.source.displayName}' in Admin -> Integrations",
                )
            }
            val allowedForState =
                computeAllowedDecisionsForRequest(
                    record = existing,
                    effectiveDecisions = provider.capabilities.supportedDecisions,
                )
            ensure(kind in allowedForState) {
                MiruError.Conflict(
                    "Action '${kind.wireValue}' is not allowed for a '${existing.requestStatus.wireValue}' request",
                )
            }

            val decision = buildCanonicalDecision(kind, existing.externalRequestId, validatedReason)

            val decisionOutcome =
                when (val outcome = provider.applyDecision(decision)) {
                    is Either.Right -> outcome.value
                    is Either.Left -> {
                        handleUpstreamAuthFailure(provider, outcome.value).bind()
                        raise(outcome.value)
                    }
                }

            val nowMs = clock()
            when (decisionOutcome) {
                is CanonicalRequestDecisionOutcome.Removed -> {
                    mediaRequestRepository.deleteById(existing.id).map {}.bind()
                    restoreSourceStatusIfDegraded(provider, nowMs).bind()
                    onMutationCompleted()
                    val removedSnapshot =
                        existing.copy(
                            requestStatus = CanonicalRequestStatus.CANCELLED,
                            updatedAtMs = nowMs,
                            syncedAtMs = nowMs,
                        )
                    queryService.hydrateSingleRecord(removedSnapshot).bind()
                }
                is CanonicalRequestDecisionOutcome.Updated -> {
                    val updatedCanonical = decisionOutcome.request
                    val mediaEntityId = resolveSingleEntityId(updatedCanonical).bind() ?: existing.mediaEntityId
                    val entityMeta =
                        if (mediaEntityId != null) {
                            mediaRequestRepository.resolveMediaMetadataForEntities(listOf(mediaEntityId)).bind()
                        } else {
                            emptyMap()
                        }
                    val actorLookup = buildActorLookup().bind()
                    val recordToPersist =
                        toCacheRecord(
                            provider = provider,
                            req = updatedCanonical,
                            mediaEntityId = mediaEntityId,
                            entityMetadata = entityMeta,
                            actorLookup = actorLookup,
                            syncedAtMs = nowMs,
                            idGenerator = { existing.id.ifBlank { UUID.randomUUID().toString() } },
                            existingRecord = existing,
                        )
                    val persisted = mediaRequestRepository.upsertOne(recordToPersist).bind()
                    restoreSourceStatusIfDegraded(provider, nowMs).bind()
                    onMutationCompleted()
                    queryService.hydrateSingleRecord(persisted).bind()
                }
            }
        }

    private fun buildCanonicalDecision(
        kind: CanonicalRequestDecisionKind,
        externalRequestId: String,
        validatedReason: String?,
    ): CanonicalRequestDecision =
        when (kind) {
            CanonicalRequestDecisionKind.APPROVE ->
                CanonicalRequestDecision.Approve(externalRequestId = externalRequestId)
            CanonicalRequestDecisionKind.DECLINE ->
                CanonicalRequestDecision.Decline(externalRequestId = externalRequestId, reason = validatedReason)
            CanonicalRequestDecisionKind.RETRY ->
                CanonicalRequestDecision.Retry(externalRequestId = externalRequestId)
            CanonicalRequestDecisionKind.CANCEL ->
                CanonicalRequestDecision.Cancel(externalRequestId = externalRequestId, reason = validatedReason)
        }

    private suspend fun handleUpstreamAuthFailure(
        provider: CanonicalRequestProvider,
        error: MiruError,
    ): Either<MiruError.PersistenceError, Unit> =
        either {
            if (error !is MiruError.UpstreamAuthError) return@either
            val source = provider.source
            val existingStatus = mediaRequestRepository.findSourceStatus(source.providerType, source.instanceId).bind()
            val errorMessage = redactRequestSyncError(error)
            when (error.reason) {
                UpstreamAuthReason.INSUFFICIENT_SCOPE -> {
                    mediaRequestRepository
                        .upsertSourceStatus(
                            MediaRequestSourceStatusRecord(
                                sourceType = source.providerType,
                                sourceInstanceId = source.instanceId,
                                serverId = source.serverId,
                                requestsEnabled = existingStatus?.requestsEnabled ?: true,
                                accessMode = CanonicalAccessMode.READ_ONLY,
                                effectiveDecisions = emptySet(),
                                needsApprovalCount = existingStatus?.needsApprovalCount,
                                inProgressCount = existingStatus?.inProgressCount,
                                failedCount = existingStatus?.failedCount,
                                doneCount = existingStatus?.doneCount,
                                lastSyncedAtMs = existingStatus?.lastSyncedAtMs,
                                lastError = errorMessage,
                            ),
                        ).map {}
                        .bind()
                }
                UpstreamAuthReason.INVALID_CREDENTIALS -> {
                    mediaRequestRepository
                        .upsertSourceStatus(
                            MediaRequestSourceStatusRecord(
                                sourceType = source.providerType,
                                sourceInstanceId = source.instanceId,
                                serverId = source.serverId,
                                requestsEnabled = existingStatus?.requestsEnabled ?: true,
                                accessMode = CanonicalAccessMode.UNAVAILABLE,
                                effectiveDecisions = emptySet(),
                                needsApprovalCount = existingStatus?.needsApprovalCount,
                                inProgressCount = existingStatus?.inProgressCount,
                                failedCount = existingStatus?.failedCount,
                                doneCount = existingStatus?.doneCount,
                                lastSyncedAtMs = existingStatus?.lastSyncedAtMs,
                                lastError = errorMessage,
                            ),
                        ).map {}
                        .bind()
                }
                UpstreamAuthReason.UNSPECIFIED -> Unit
            }
        }

    private suspend fun restoreSourceStatusIfDegraded(
        provider: CanonicalRequestProvider,
        nowMs: Long,
    ): Either<MiruError.PersistenceError, Unit> =
        either {
            val source = provider.source
            val existing = mediaRequestRepository.findSourceStatus(source.providerType, source.instanceId).bind()
            if (existing == null || existing.accessMode != CanonicalAccessMode.FULL || existing.lastError != null) {
                mediaRequestRepository
                    .upsertSourceStatus(
                        MediaRequestSourceStatusRecord(
                            sourceType = source.providerType,
                            sourceInstanceId = source.instanceId,
                            serverId = source.serverId,
                            requestsEnabled = true,
                            accessMode = CanonicalAccessMode.FULL,
                            effectiveDecisions = provider.capabilities.supportedDecisions,
                            needsApprovalCount = existing?.needsApprovalCount,
                            inProgressCount = existing?.inProgressCount,
                            failedCount = existing?.failedCount,
                            doneCount = existing?.doneCount,
                            lastSyncedAtMs = existing?.lastSyncedAtMs ?: nowMs,
                            lastError = null,
                        ),
                    ).map {}
                    .bind()
            }
        }

    private suspend fun resolveSingleEntityId(
        request: CanonicalMediaRequest,
    ): Either<MiruError.PersistenceError, Long?> =
        either {
            val candidateGuids =
                buildList {
                    request.externalIds.tmdbId?.let { add("tmdb://$it") }
                    request.externalIds.tvdbId?.let { add("tvdb://$it") }
                    request.externalIds.imdbId?.trim()?.takeIf(String::isNotEmpty)?.let { add("imdb://$it") }
                }
            if (candidateGuids.isNotEmpty()) {
                val byGuid =
                    mediaGraphReadRepository
                        .resolveMediaEntityIdsByExternalGuids(request.mediaType.miruMediaType, candidateGuids)
                        .bind()
                candidateGuids.firstNotNullOfOrNull { byGuid[it] }?.let { return@either it }
            }
            val candidateKeys = request.candidateMediaKeys()
            if (candidateKeys.isEmpty()) return@either null
            val byKeys =
                mediaGraphReadRepository
                    .resolveMediaEntityIdsByRatingKeys(request.mediaType.miruMediaType, candidateKeys)
                    .bind()
            candidateKeys.firstNotNullOfOrNull { byKeys[it] }
        }

    private suspend fun buildActorLookup(): Either<MiruError.PersistenceError, CanonicalActorIdentityLookup> =
        either {
            val users = userRepository.findAll().bind()
            val mediaUserToAccount = authAccountRepository.findAllMediaUserLinks().bind()
            val accounts = authAccountRepository.findAll().bind()
            CanonicalActorIdentityLookup.from(
                users = users,
                mediaUserToAccount = mediaUserToAccount,
                accounts = accounts,
            )
        }
}
