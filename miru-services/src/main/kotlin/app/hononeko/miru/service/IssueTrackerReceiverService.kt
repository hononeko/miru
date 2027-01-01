package app.hononeko.miru.service

import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalActorRef
import app.hononeko.miru.canonical.CanonicalMediaType
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.issues.CanonicalIssueCategory
import app.hononeko.miru.issues.CanonicalIssuePlaybackContext
import app.hononeko.miru.issues.CanonicalIssueReport
import app.hononeko.miru.issues.CanonicalIssueStatus
import app.hononeko.miru.issues.CanonicalIssueVersion
import app.hononeko.miru.notification.UserNotificationEmitter
import app.hononeko.miru.persistence.model.DeduplicatedReportedIssue
import app.hononeko.miru.persistence.model.ReportedIssueCacheRecord
import app.hononeko.miru.persistence.model.ReportedIssueDetailPayload
import app.hononeko.miru.persistence.model.ReportedIssueSourceStatusRecord
import app.hononeko.miru.persistence.model.ReportedIssueTrackerFilingRecord
import app.hononeko.miru.persistence.model.ReportedIssueTrackerFilingState
import app.hononeko.miru.persistence.model.ReportedIssueTrackerMessageDirection
import app.hononeko.miru.persistence.model.ReportedIssueTrackerMessageRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.MediaGraphReadRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.ReportedIssueRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.webhook.WebhookEmitter
import app.hononeko.miru.webhook.inbound.InboundWebhookTopic
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.util.Locale
import java.util.UUID

private const val MAX_FILING_REF_LENGTH = 64
private const val MAX_SILO_ISSUE_ID_LENGTH = 128
private const val MAX_TRACKER_BATCH_IDS = 100
private const val MAX_TRACKER_MESSAGE_BODY = 2_000
private const val MAX_TRACKER_MESSAGES_PAGE = 100
private const val DEFAULT_TRACKER_MESSAGES_PAGE = 50
private const val MAX_TRACKER_NOTE_LENGTH = 2_000

/**
 * Authenticated, least-privilege receiver service implementing `silo-plugin-sdk`'s
 * `issue_tracker.v1` + `IssueTrackerMessages` contract (`CreateIssue`, `FindIssue`, `GetIssues`,
 * `SetIssueStatus`, `PostMessage`, `GetMessages`, `TestConnection`) over ADR-006 source-bound
 * inbound webhook endpoints (MRU-380).
 *
 * Reconciles cleanly with native REST polling by `(sourceType, sourceInstanceId, externalIssueId)`
 * so zero duplicate rows are created in `reported_issues_cache`, enforces monotonic
 * `status_generation` ordering, fences settled `filing_ref`s against late creates, and provides
 * cursor-based comment relay with `silo_message_id` deduplication and echo-loop prevention.
 */
@Suppress("TooManyFunctions")
class IssueTrackerReceiverService(
    private val reportedIssueRepository: ReportedIssueRepository,
    private val mediaServerRepository: MediaServerRepository,
    private val mediaGraphReadRepository: MediaGraphReadRepository,
    private val userRepository: UserRepository,
    private val authAccountRepository: AuthAccountRepository,
    private val userNotificationEmitter: UserNotificationEmitter = UserNotificationEmitter.Noop,
    private val webhookEmitter: WebhookEmitter = WebhookEmitter.Noop,
    private val authMode: AuthMode = AuthMode.LOCAL,
    private val clock: () -> Long = System::currentTimeMillis,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
) {
    private data class BoundTrackerScope(
        val sourceType: String,
        val sourceInstanceId: String,
        val serverId: String?,
        val sourceDisplayName: String,
        val receiverBaseUrl: String?,
    )

    suspend fun testConnection(
        verified: VerifiedInboundWebhook,
    ): Either<MiruError, IssueTrackerTestConnectionResult> =
        either {
            val scope = resolveBoundScope(verified).bind()
            IssueTrackerTestConnectionResult(
                ok = true,
                message = "Connected to Miru issue tracker receiver for ${scope.sourceDisplayName}.",
                sourceType = scope.sourceType,
                sourceInstanceId = scope.sourceInstanceId,
            )
        }

    suspend fun createIssue(
        verified: VerifiedInboundWebhook,
        input: IssueTrackerCreateInput,
    ): Either<MiruError, IssueTrackerCreateResult> =
        either {
            val scope = resolveBoundScope(verified).bind()
            val siloIssueId = validateSiloIssueId(input.siloIssueId).bind()
            val filingRef = resolveFilingRef(input.filingRef, siloIssueId).bind()

            // 1. Check filing_ref idempotency & settlement fence first.
            checkExistingFiling(scope, filingRef).bind()?.let { return@either it }

            // 2. Reconcile against any existing REST-synced or prior row by (sourceType, sourceInstanceId, siloIssueId).
            val existingByExternal =
                reportedIssueRepository
                    .findByExternalKey(scope.sourceType, scope.sourceInstanceId, siloIssueId)
                    .bind()
            val nowMs = clock()
            val mediaType = CanonicalMediaType.parse(input.targetKind)
            val extIds = extractTrackerExternalIds(input)
            val resolvedEntityId =
                resolveMediaEntityId(mediaType, extIds.tmdbId, extIds.tvdbId, extIds.imdbId).bind()
                    ?: existingByExternal?.mediaEntityId
            val actorContext = buildActorContext().bind()
            val reporterActor = buildTrackerReporterActor(input.reporter)
            val (resolvedUserId, resolvedAccountId) = actorContext.lookup.resolve(reporterActor, scope.serverId)

            val recordToPersist =
                buildTrackerIssueCacheRecord(
                    scope = scope,
                    siloIssueId = siloIssueId,
                    filingRef = filingRef,
                    input = input,
                    mediaType = mediaType,
                    extIds = extIds,
                    existingByExternal = existingByExternal,
                    resolvedEntityId = resolvedEntityId,
                    resolvedUserId = resolvedUserId,
                    resolvedAccountId = resolvedAccountId,
                    reporterActor = reporterActor,
                    nowMs = nowMs,
                )

            val persisted = reportedIssueRepository.upsertOne(recordToPersist).bind()
            reportedIssueRepository
                .upsertTrackerFiling(
                    ReportedIssueTrackerFilingRecord(
                        sourceType = scope.sourceType,
                        sourceInstanceId = scope.sourceInstanceId,
                        filingRef = filingRef,
                        issueId = persisted.id,
                        siloIssueId = siloIssueId,
                        state = ReportedIssueTrackerFilingState.FILED,
                        settledAtMs = null,
                        createdAtMs = nowMs,
                    ),
                ).map {}
                .bind()
            ensureSourceStatusPresent(scope, nowMs).bind()

            if (existingByExternal == null && persisted.status == CanonicalIssueStatus.OPEN) {
                dispatchReportedIssueNotifications(
                    newlyReported = listOf(DeduplicatedReportedIssue(primary = persisted)),
                    sourceDisplayNames = mapOf((scope.sourceType to scope.sourceInstanceId) to scope.sourceDisplayName),
                    actorContext = actorContext,
                    nowMs = nowMs,
                    userNotificationEmitter = userNotificationEmitter,
                    webhookEmitter = webhookEmitter,
                )
            }

            IssueTrackerCreateResult(
                outcome = if (existingByExternal != null) "found" else "created",
                externalId = persisted.id,
                externalUrl = buildIssueExternalUrl(scope.receiverBaseUrl, persisted.id),
                status = toTrackerWireStatus(persisted.status),
            )
        }

    private data class ExtractedTrackerExternalIds(
        val tmdbId: Long?,
        val tvdbId: Long?,
        val imdbId: String?,
    )

    private suspend fun checkExistingFiling(
        scope: BoundTrackerScope,
        filingRef: String,
    ): Either<MiruError, IssueTrackerCreateResult?> =
        either {
            val existingFiling =
                reportedIssueRepository
                    .findTrackerFiling(scope.sourceType, scope.sourceInstanceId, filingRef)
                    .bind()
                    ?: return@either null
            if (existingFiling.state == ReportedIssueTrackerFilingState.SETTLED) {
                return@either IssueTrackerCreateResult(
                    outcome = "held",
                    message = "Filing reference '$filingRef' was already settled by FindIssue.",
                    nothingFiled = true,
                )
            }
            val linked =
                existingFiling.issueId?.let { reportedIssueRepository.findById(it).bind() }
                    ?: reportedIssueRepository.findByFilingRef(scope.sourceType, scope.sourceInstanceId, filingRef).bind()
            linked?.let {
                IssueTrackerCreateResult(
                    outcome = "found",
                    externalId = it.id,
                    externalUrl = buildIssueExternalUrl(scope.receiverBaseUrl, it.id),
                    status = toTrackerWireStatus(it.status),
                )
            }
        }

    private fun extractTrackerExternalIds(input: IssueTrackerCreateInput): ExtractedTrackerExternalIds {
        val tmdbId =
            input.ids["tmdb"]?.trim()?.toLongOrNull()?.takeIf { it > 0L }
                ?: input.episodeIds["tmdb"]?.trim()?.toLongOrNull()?.takeIf { it > 0L }
        val tvdbId =
            input.ids["tvdb"]?.trim()?.toLongOrNull()?.takeIf { it > 0L }
                ?: input.episodeIds["tvdb"]?.trim()?.toLongOrNull()?.takeIf { it > 0L }
        val imdbId =
            input.ids["imdb"]?.trim()?.takeIf(String::isNotEmpty)
                ?: input.episodeIds["imdb"]?.trim()?.takeIf(String::isNotEmpty)
        return ExtractedTrackerExternalIds(tmdbId = tmdbId, tvdbId = tvdbId, imdbId = imdbId)
    }

    private fun buildTrackerReporterActor(reporter: IssueTrackerReporterInput?): CanonicalActorRef? =
        reporter?.let { r ->
            CanonicalActorRef(
                displayName = r.displayName?.trim()?.takeIf(String::isNotEmpty),
                email = r.email?.trim()?.takeIf(String::isNotEmpty),
            )
        }

    @Suppress("LongParameterList")
    private fun buildTrackerIssueCacheRecord(
        scope: BoundTrackerScope,
        siloIssueId: String,
        filingRef: String,
        input: IssueTrackerCreateInput,
        mediaType: CanonicalMediaType,
        extIds: ExtractedTrackerExternalIds,
        existingByExternal: ReportedIssueCacheRecord?,
        resolvedEntityId: Long?,
        resolvedUserId: String?,
        resolvedAccountId: String?,
        reporterActor: CanonicalActorRef?,
        nowMs: Long,
    ): ReportedIssueCacheRecord {
        val createdMs = input.createdAtMs?.takeIf { it > 0L } ?: nowMs
        val version = buildCanonicalVersion(input.versionLabel, input.version)
        val initialReport =
            buildInitialReport(
                siloIssueId = siloIssueId,
                reporterActor = reporterActor,
                message = input.message,
                positionMs = input.positionMs,
                playbackSessionId = input.playbackSessionId,
                createdMs = createdMs,
            )
        val mergedDetail =
            mergeTrackerCreateDetail(
                existing = existingByExternal?.detail,
                version = version,
                initialReport = initialReport,
            )
        return ReportedIssueCacheRecord(
            id = existingByExternal?.id ?: idGenerator(),
            sourceType = scope.sourceType,
            sourceInstanceId = scope.sourceInstanceId,
            serverId = scope.serverId,
            externalIssueId = siloIssueId,
            revision = existingByExternal?.revision,
            status = existingByExternal?.status ?: CanonicalIssueStatus.OPEN,
            category = CanonicalIssueCategory.parse(input.category),
            mediaType = mediaType,
            title = input.title?.trim()?.takeIf(String::isNotEmpty) ?: existingByExternal?.title,
            episodeTitle = input.episodeTitle?.trim()?.takeIf(String::isNotEmpty) ?: existingByExternal?.episodeTitle,
            year = input.year?.takeIf { it > 0 } ?: existingByExternal?.year,
            seasonNumber = input.seasonNumber?.takeIf { it >= 0 } ?: existingByExternal?.seasonNumber,
            episodeNumber = input.episodeNumber?.takeIf { it >= 0 } ?: existingByExternal?.episodeNumber,
            tmdbId = extIds.tmdbId ?: existingByExternal?.tmdbId,
            tvdbId = extIds.tvdbId ?: existingByExternal?.tvdbId,
            imdbId = extIds.imdbId ?: existingByExternal?.imdbId,
            sourceContentId = existingByExternal?.sourceContentId,
            sourceSeriesId = existingByExternal?.sourceSeriesId,
            mediaEntityId = resolvedEntityId,
            miruUserId = resolvedUserId ?: existingByExternal?.miruUserId,
            miruAccountId = resolvedAccountId ?: existingByExternal?.miruAccountId,
            reporterDisplayName = reporterActor?.displayName ?: existingByExternal?.reporterDisplayName,
            reportCount = maxOf(1, existingByExternal?.reportCount ?: 1),
            summaryText = input.message.trim().takeIf(String::isNotEmpty) ?: existingByExternal?.summaryText,
            resolutionNote = existingByExternal?.resolutionNote,
            mirroredProviderHint = existingByExternal?.mirroredProviderHint,
            mirroredExternalId = existingByExternal?.mirroredExternalId,
            mirroredExternalUrl = existingByExternal?.mirroredExternalUrl,
            playbackSessionId =
                input.playbackSessionId?.trim()?.takeIf(String::isNotEmpty) ?: existingByExternal?.playbackSessionId,
            detail = mergedDetail,
            reportedAtMs = existingByExternal?.reportedAtMs ?: createdMs,
            updatedAtMs = maxOf(existingByExternal?.updatedAtMs ?: 0L, createdMs, nowMs),
            resolvedAtMs = existingByExternal?.resolvedAtMs,
            firstSeenAtMs = existingByExternal?.firstSeenAtMs ?: nowMs,
            syncedAtMs = nowMs,
            filingRef = filingRef,
            statusGeneration = existingByExternal?.statusGeneration ?: 0L,
            trackerManaged = true,
        )
    }

    suspend fun findIssue(
        verified: VerifiedInboundWebhook,
        input: IssueTrackerCreateInput,
    ): Either<MiruError, IssueTrackerFindResult> =
        either {
            val scope = resolveBoundScope(verified).bind()
            val siloIssueId = validateSiloIssueId(input.siloIssueId).bind()
            val filingRef = resolveFilingRef(input.filingRef, siloIssueId).bind()

            val existingFiling =
                reportedIssueRepository
                    .findTrackerFiling(scope.sourceType, scope.sourceInstanceId, filingRef)
                    .bind()
            if (existingFiling != null && existingFiling.state == ReportedIssueTrackerFilingState.FILED) {
                val found =
                    existingFiling.issueId?.let { reportedIssueRepository.findById(it).bind() }
                        ?: reportedIssueRepository.findByFilingRef(scope.sourceType, scope.sourceInstanceId, filingRef).bind()
                if (found != null) {
                    return@either IssueTrackerFindResult(
                        outcome = "found",
                        externalId = found.id,
                        externalUrl = buildIssueExternalUrl(scope.receiverBaseUrl, found.id),
                        status = toTrackerWireStatus(found.status),
                    )
                }
            }

            val byFilingOrExternal =
                reportedIssueRepository.findByFilingRef(scope.sourceType, scope.sourceInstanceId, filingRef).bind()
                    ?: reportedIssueRepository.findByExternalKey(scope.sourceType, scope.sourceInstanceId, siloIssueId).bind()
            if (byFilingOrExternal != null && byFilingOrExternal.trackerManaged) {
                return@either IssueTrackerFindResult(
                    outcome = "found",
                    externalId = byFilingOrExternal.id,
                    externalUrl = buildIssueExternalUrl(scope.receiverBaseUrl, byFilingOrExternal.id),
                    status = toTrackerWireStatus(byFilingOrExternal.status),
                )
            }

            // Record settled fence so a late-arriving CreateIssue for this filing_ref never resurrects it.
            val nowMs = clock()
            reportedIssueRepository
                .upsertTrackerFiling(
                    ReportedIssueTrackerFilingRecord(
                        sourceType = scope.sourceType,
                        sourceInstanceId = scope.sourceInstanceId,
                        filingRef = filingRef,
                        issueId = null,
                        siloIssueId = siloIssueId,
                        state = ReportedIssueTrackerFilingState.SETTLED,
                        settledAtMs = nowMs,
                        createdAtMs = existingFiling?.createdAtMs ?: nowMs,
                    ),
                ).map {}
                .bind()

            IssueTrackerFindResult(outcome = "not_found")
        }

    suspend fun getIssues(
        verified: VerifiedInboundWebhook,
        externalIds: List<String>,
    ): Either<MiruError, List<IssueTrackerStateItem>> =
        either {
            val scope = resolveBoundScope(verified).bind()
            ensure(externalIds.size <= MAX_TRACKER_BATCH_IDS) {
                MiruError.ValidationError(
                    message = "externalIds must contain at most $MAX_TRACKER_BATCH_IDS entries",
                    fieldErrors = mapOf("externalIds" to "must contain at most $MAX_TRACKER_BATCH_IDS entries"),
                )
            }
            val cleanIds = externalIds.map { it.trim() }
            val byId =
                reportedIssueRepository
                    .findByIdsForSource(scope.sourceType, scope.sourceInstanceId, cleanIds)
                    .bind()
                    .associateBy { it.id }

            cleanIds.map { requestedId ->
                val record = byId[requestedId]
                if (record == null) {
                    IssueTrackerStateItem(
                        externalId = requestedId,
                        outcome = "missing",
                    )
                } else {
                    IssueTrackerStateItem(
                        externalId = record.id,
                        outcome = "found",
                        status = toTrackerWireStatus(record.status),
                        updatedAtMs = record.updatedAtMs,
                        statusGeneration = record.statusGeneration,
                        note = record.resolutionNote?.trim()?.take(MAX_TRACKER_NOTE_LENGTH)?.takeIf(String::isNotEmpty),
                    )
                }
            }
        }

    suspend fun setIssueStatus(
        verified: VerifiedInboundWebhook,
        externalId: String,
        input: IssueTrackerSetStatusInput,
    ): Either<MiruError, IssueTrackerSetStatusResult> =
        either {
            val scope = resolveBoundScope(verified).bind()
            val normalizedId = externalId.trim()
            ensure(normalizedId.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "externalId must not be blank",
                    fieldErrors = mapOf("externalId" to "must not be blank"),
                )
            }
            val parsedStatus =
                when (input.status.trim().lowercase(Locale.ROOT)) {
                    "open" -> CanonicalIssueStatus.OPEN
                    "resolved" -> CanonicalIssueStatus.RESOLVED
                    else ->
                        raise(
                            MiruError.ValidationError(
                                message = "Invalid tracker status '${input.status}'",
                                fieldErrors = mapOf("status" to "must be 'open' or 'resolved'"),
                            ),
                        )
                }
            ensure(input.generation >= 0L) {
                MiruError.ValidationError(
                    message = "generation must be >= 0",
                    fieldErrors = mapOf("generation" to "must be non-negative"),
                )
            }
            val nowMs = clock()
            val updated =
                reportedIssueRepository
                    .applyTrackerStatusGeneration(
                        sourceType = scope.sourceType,
                        sourceInstanceId = scope.sourceInstanceId,
                        issueId = normalizedId,
                        status = parsedStatus,
                        generation = input.generation,
                        updatedAtMs = nowMs,
                        resolvedAtMs = if (parsedStatus == CanonicalIssueStatus.OPEN) null else nowMs,
                    ).bind()
                    ?: return@either IssueTrackerSetStatusResult(outcome = "missing")

            IssueTrackerSetStatusResult(
                outcome = "done",
                status = toTrackerWireStatus(updated.status),
            )
        }

    suspend fun postMessage(
        verified: VerifiedInboundWebhook,
        externalId: String,
        input: IssueTrackerPostMessageInput,
    ): Either<MiruError, IssueTrackerPostMessageResult> =
        either {
            val scope = resolveBoundScope(verified).bind()
            val normalizedId = externalId.trim()
            val issue =
                reportedIssueRepository
                    .findByIdsForSource(scope.sourceType, scope.sourceInstanceId, listOf(normalizedId))
                    .bind()
                    .firstOrNull()
                    ?: return@either IssueTrackerPostMessageResult(outcome = "missing")

            val siloMessageId = input.siloMessageId.trim()
            if (siloMessageId.isEmpty() || siloMessageId.length > MAX_SILO_ISSUE_ID_LENGTH) {
                return@either IssueTrackerPostMessageResult(
                    outcome = "rejected",
                    message = "silo_message_id must be between 1 and $MAX_SILO_ISSUE_ID_LENGTH characters.",
                )
            }
            val body = input.body.trim()
            if (body.isEmpty() || body.length > MAX_TRACKER_MESSAGE_BODY) {
                return@either IssueTrackerPostMessageResult(
                    outcome = "rejected",
                    message = "Message body must be between 1 and $MAX_TRACKER_MESSAGE_BODY characters.",
                )
            }

            // Idempotency check on (issue_id, silo_message_id).
            val existingMsg = reportedIssueRepository.findTrackerMessageBySiloId(issue.id, siloMessageId).bind()
            if (existingMsg != null) {
                return@either IssueTrackerPostMessageResult(
                    outcome = "found",
                    externalMessageId = existingMsg.externalMessageId,
                )
            }

            val nowMs = clock()
            val createdAtMs = input.createdAtMs?.takeIf { it > 0L } ?: nowMs
            val authorRole =
                if (input.authorRole.trim().equals("admin", ignoreCase = true)) "admin" else "reporter"
            val authorLabel = input.authorDisplayName?.trim()?.takeIf(String::isNotEmpty)
            val inserted =
                reportedIssueRepository
                    .insertTrackerMessage(
                        ReportedIssueTrackerMessageRecord(
                            externalMessageId = idGenerator(),
                            issueId = issue.id,
                            sourceType = scope.sourceType,
                            sourceInstanceId = scope.sourceInstanceId,
                            direction = ReportedIssueTrackerMessageDirection.INBOUND,
                            siloMessageId = siloMessageId,
                            siloSeq = input.seq.takeIf { it > 0L },
                            authorRole = authorRole,
                            authorLabel = authorLabel,
                            body = body,
                            reporterVisible = true,
                            createdAtMs = createdAtMs,
                        ),
                    ).bind()

            val updatedIssue =
                issue.copy(
                    updatedAtMs = maxOf(issue.updatedAtMs, createdAtMs, nowMs),
                    syncedAtMs = nowMs,
                )
            reportedIssueRepository.upsertOne(updatedIssue).map {}.bind()

            IssueTrackerPostMessageResult(
                outcome = "posted",
                externalMessageId = inserted.externalMessageId,
            )
        }

    suspend fun getMessages(
        verified: VerifiedInboundWebhook,
        externalId: String,
        cursor: String?,
        limit: Int = DEFAULT_TRACKER_MESSAGES_PAGE,
    ): Either<MiruError, IssueTrackerGetMessagesResult> =
        either {
            val scope = resolveBoundScope(verified).bind()
            val normalizedId = externalId.trim()
            val issue =
                reportedIssueRepository
                    .findByIdsForSource(scope.sourceType, scope.sourceInstanceId, listOf(normalizedId))
                    .bind()
                    .firstOrNull()
                    ?: return@either IssueTrackerGetMessagesResult(outcome = "missing")

            val trimmedCursor = cursor?.trim().orEmpty()
            val afterCursorId =
                if (trimmedCursor.isEmpty()) {
                    0L
                } else {
                    trimmedCursor.toLongOrNull()?.takeIf { it >= 0L }
                        ?: return@either IssueTrackerGetMessagesResult(
                            outcome = "cursor_expired",
                            resumeCursor = "0",
                            message = "Invalid cursor; resume from cursor 0.",
                        )
                }

            val safeLimit = limit.coerceIn(1, MAX_TRACKER_MESSAGES_PAGE)
            // Return only Miru-authored OUTBOUND messages so Silo never receives its own relayed
            // PostMessage comments back as echoes.
            val rows =
                reportedIssueRepository
                    .findTrackerMessagesAfterCursor(
                        issueId = issue.id,
                        afterCursorId = afterCursorId,
                        limit = safeLimit,
                        direction = ReportedIssueTrackerMessageDirection.OUTBOUND,
                    ).bind()
            val nextCursor = (rows.lastOrNull()?.cursorId ?: afterCursorId).toString()

            IssueTrackerGetMessagesResult(
                outcome = "ok",
                messages =
                    rows.map { row ->
                        IssueTrackerOutboundMessage(
                            externalMessageId = row.externalMessageId,
                            body = row.body,
                            createdAtMs = row.createdAtMs,
                            authorLabel = row.authorLabel,
                            reporterVisible = row.reporterVisible,
                            siloMessageId = row.siloMessageId,
                        )
                    },
                nextCursor = nextCursor,
            )
        }

    private suspend fun resolveBoundScope(
        verified: VerifiedInboundWebhook,
    ): Either<MiruError, BoundTrackerScope> =
        either {
            val endpoint = verified.endpoint
            ensure(InboundWebhookTopic.REPORTED_ISSUES in endpoint.allowedTopics) {
                MiruError.Forbidden(
                    "Inbound webhook endpoint '${endpoint.name}' is not authorized for the 'reported_issues' topic.",
                )
            }
            val sourceType =
                endpoint.sourceType?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty)
                    ?: raise(
                        MiruError.Forbidden(
                            "Inbound webhook endpoint '${endpoint.name}' must be bound to a specific media server source.",
                        ),
                    )
            val sourceInstanceId =
                endpoint.sourceInstanceId?.trim()?.takeIf(String::isNotEmpty)
                    ?: raise(
                        MiruError.Forbidden(
                            "Inbound webhook endpoint '${endpoint.name}' must be bound to a specific media server instance.",
                        ),
                    )
            val server = mediaServerRepository.findById(sourceInstanceId).bind()
            BoundTrackerScope(
                sourceType = sourceType,
                sourceInstanceId = sourceInstanceId,
                serverId = server?.id,
                sourceDisplayName = server?.name ?: sourceType.replaceFirstChar { it.uppercaseChar() },
                receiverBaseUrl = endpoint.receiverBaseUrl?.trim()?.trimEnd('/')?.takeIf(String::isNotEmpty),
            )
        }

    private suspend fun ensureSourceStatusPresent(
        scope: BoundTrackerScope,
        nowMs: Long,
    ): Either<MiruError.PersistenceError, Unit> =
        either {
            val existing = reportedIssueRepository.findSourceStatus(scope.sourceType, scope.sourceInstanceId).bind()
            if (existing == null) {
                reportedIssueRepository
                    .upsertSourceStatus(
                        ReportedIssueSourceStatusRecord(
                            sourceType = scope.sourceType,
                            sourceInstanceId = scope.sourceInstanceId,
                            serverId = scope.serverId,
                            reportingEnabled = true,
                            accessMode = CanonicalAccessMode.FULL,
                            effectiveDecisions = TRACKER_MANAGED_ISSUE_DECISIONS,
                            lastSyncedAtMs = nowMs,
                        ),
                    ).map {}
                    .bind()
            }
        }

    private suspend fun resolveMediaEntityId(
        mediaType: CanonicalMediaType,
        tmdbId: Long?,
        tvdbId: Long?,
        imdbId: String?,
    ): Either<MiruError.PersistenceError, Long?> =
        either {
            val guids =
                buildList {
                    tmdbId?.let { add("tmdb://$it") }
                    tvdbId?.let { add("tvdb://$it") }
                    imdbId?.let { add("imdb://${it.lowercase(Locale.ROOT)}") }
                }
            if (guids.isEmpty()) return@either null
            val byGuid =
                mediaGraphReadRepository
                    .resolveMediaEntityIdsByExternalGuids(mediaType.toGraphMediaType(), guids)
                    .bind()
            guids.firstNotNullOfOrNull { byGuid[it] }
        }

    private suspend fun buildActorContext(): Either<MiruError, ReportedIssueActorContext> =
        either {
            val users = userRepository.findAll().bind()
            val links = authAccountRepository.findAllMediaUserLinks().bind()
            val accounts = authAccountRepository.findAll().bind()
            ReportedIssueActorContext.from(
                users = users,
                mediaUserToAccount = links,
                accounts = accounts,
                authMode = authMode,
            )
        }

    private fun validateSiloIssueId(raw: String): Either<MiruError.ValidationError, String> =
        either {
            val trimmed = raw.trim()
            ensure(trimmed.isNotEmpty() && trimmed.length <= MAX_SILO_ISSUE_ID_LENGTH) {
                MiruError.ValidationError(
                    message = "siloIssueId must be between 1 and $MAX_SILO_ISSUE_ID_LENGTH characters",
                    fieldErrors = mapOf("siloIssueId" to "must be 1..$MAX_SILO_ISSUE_ID_LENGTH characters"),
                )
            }
            trimmed
        }

    private fun resolveFilingRef(
        rawFilingRef: String?,
        siloIssueId: String,
    ): Either<MiruError.ValidationError, String> =
        either {
            val candidate = rawFilingRef?.trim()?.takeIf(String::isNotEmpty) ?: siloIssueId
            ensure(candidate.length <= MAX_FILING_REF_LENGTH) {
                MiruError.ValidationError(
                    message = "filingRef must be at most $MAX_FILING_REF_LENGTH characters",
                    fieldErrors = mapOf("filingRef" to "must be at most $MAX_FILING_REF_LENGTH characters"),
                )
            }
            candidate
        }

    private fun buildCanonicalVersion(
        versionLabel: String?,
        version: IssueTrackerVersionInput?,
    ): CanonicalIssueVersion? {
        val label = versionLabel?.trim()?.takeIf(String::isNotEmpty)
        if (label == null && version == null) return null
        val hdr =
            version?.dynamicRange?.trim()?.lowercase(Locale.ROOT)?.let { dr ->
                dr.isNotEmpty() && dr != "sdr"
            }
        return CanonicalIssueVersion(
            label = label,
            edition = version?.edition?.trim()?.takeIf(String::isNotEmpty),
            resolution = version?.resolution?.trim()?.takeIf(String::isNotEmpty),
            videoCodec = version?.videoCodec?.trim()?.takeIf(String::isNotEmpty),
            hdr = hdr,
        )
    }

    private fun buildInitialReport(
        siloIssueId: String,
        reporterActor: CanonicalActorRef?,
        message: String,
        positionMs: Long?,
        playbackSessionId: String?,
        createdMs: Long,
    ): CanonicalIssueReport? {
        val desc = message.trim()
        if (desc.isEmpty() && reporterActor == null) return null
        return CanonicalIssueReport(
            id = "tracker-report-$siloIssueId",
            reporter = reporterActor ?: CanonicalActorRef(),
            description = desc,
            positionMs = positionMs?.takeIf { it >= 0L },
            playbackContext =
                playbackSessionId?.trim()?.takeIf(String::isNotEmpty)?.let {
                    CanonicalIssuePlaybackContext(playbackSessionId = it)
                },
            createdAtMs = createdMs,
        )
    }

    private fun mergeTrackerCreateDetail(
        existing: ReportedIssueDetailPayload?,
        version: CanonicalIssueVersion?,
        initialReport: CanonicalIssueReport?,
    ): ReportedIssueDetailPayload {
        val base = existing ?: ReportedIssueDetailPayload.EMPTY
        val reports =
            if (base.reports.isNotEmpty() || initialReport == null) {
                base.reports
            } else {
                listOf(initialReport)
            }
        return base.copy(
            detailFetched = true,
            version = version ?: base.version,
            reports = reports,
        )
    }

    private fun buildIssueExternalUrl(
        receiverBaseUrl: String?,
        issueId: String,
    ): String? = receiverBaseUrl?.let { "$it/issues?issue=$issueId" }

    private fun toTrackerWireStatus(status: CanonicalIssueStatus): String =
        if (status == CanonicalIssueStatus.OPEN) "open" else "resolved"
}
