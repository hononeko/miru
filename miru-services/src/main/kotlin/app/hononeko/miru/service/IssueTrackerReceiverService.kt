package app.hononeko.miru.service

import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalActorRef
import app.hononeko.miru.canonical.CanonicalExternalUrl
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
import app.hononeko.miru.persistence.model.TrackerFilingAttemptResult
import app.hononeko.miru.persistence.model.TrackerFindAttemptResult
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

private const val MAX_FILING_REF_LENGTH = 128
private const val MAX_SILO_ISSUE_ID_LENGTH = 128
private const val MAX_TRACKER_BATCH_IDS = 100
private const val MAX_TRACKER_MESSAGE_BODY = 2_000
private const val MAX_TRACKER_MESSAGES_PAGE = 100
private const val DEFAULT_TRACKER_MESSAGES_PAGE = 50
private const val MAX_TRACKER_NOTE_LENGTH = 2_000
private const val MAX_TRACKER_TITLE_LENGTH = 300
private const val SILO_TRUNCATION_ELLIPSIS = '\u2026'
private val SILO_ISSUE_MARKER_LINE_REGEX = Regex("""^Silo issue\s+\S+$""", RegexOption.IGNORE_CASE)
private val SILO_REPORTED_LINE_REGEX = Regex("""^Reported(?:\s+by\s+.+)?\s+via\s+Silo\.$""")
private val SILO_METADATA_HEADER_PREFIXES =
    listOf(
        "Video issue: ",
        "Audio issue: ",
        "Subtitle issue: ",
        "Wrong details or artwork: ",
        "Wrong version or edition: ",
        "Issue: ",
    )
private val SILO_METADATA_DETAIL_PREFIXES =
    listOf(
        "Version: ",
        "At: ",
        "Playback: ",
    )
private const val MAX_TRACKER_AUTHOR_LABEL_LENGTH = 200
private const val MAX_TRACKER_EMAIL_LENGTH = 320
private const val MAX_TRACKER_VERSION_LABEL_LENGTH = 200
private const val MAX_TRACKER_SESSION_ID_LENGTH = 128
private const val MAX_TRACKER_EXTERNAL_IDS_COUNT = 20
private const val MAX_TRACKER_EXTERNAL_ID_VALUE_LENGTH = 128
private val VALID_TRACKER_AUTHOR_ROLES = setOf("admin", "reporter", "system")

/**
 * Authenticated, least-privilege receiver service implementing `silo-plugin-sdk`'s
 * `issue_tracker.v1` + `IssueTrackerMessages` contract (`CreateIssue`, `FindIssue`, `GetIssues`,
 * `SetIssueStatus`, `PostMessage`, `GetMessages`, `TestConnection`) over ADR-006 source-bound
 * inbound webhook endpoints (MRU-380).
 *
 * Reconciles cleanly with native REST polling by `(sourceType, sourceInstanceId, externalIssueId)`
 * so zero duplicate rows are created in `reported_issues_cache`, enforces monotonic
 * `status_generation` ordering, fences settled `filing_ref`s atomically against late creates, and
 * provides cursor-based comment relay with `silo_message_id` deduplication and echo-loop prevention.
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
            validateCreateInputBounds(input).bind()

            // Fast-path fence check before loading media graph / user accounts on idempotent replays.
            val existingFiling =
                reportedIssueRepository
                    .findTrackerFiling(scope.sourceType, scope.sourceInstanceId, filingRef)
                    .bind()
            if (existingFiling != null) {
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
                if (linked != null) {
                    return@either IssueTrackerCreateResult(
                        outcome = "found",
                        externalId = linked.id,
                        externalUrl = buildIssueExternalUrl(scope.receiverBaseUrl, linked.id),
                        status = toTrackerWireStatus(linked.status),
                    )
                }
            }

            val nowMs = clock()
            val mediaType = CanonicalMediaType.parse(input.targetKind)
            val extIds = extractTrackerExternalIds(input)
            val resolvedEntityId =
                resolveMediaEntityId(mediaType, extIds.tmdbId, extIds.tvdbId, extIds.imdbId).bind()
            val actorContext = buildActorContext().bind()
            val reporterActor = buildTrackerReporterActor(input.reporter)
            val (resolvedUserId, resolvedAccountId) = actorContext.lookup.resolve(reporterActor, scope.serverId)

            val candidateRecord =
                buildTrackerIssueCacheRecord(
                    scope = scope,
                    siloIssueId = siloIssueId,
                    filingRef = filingRef,
                    input = input,
                    mediaType = mediaType,
                    extIds = extIds,
                    resolvedEntityId = resolvedEntityId,
                    resolvedUserId = resolvedUserId,
                    resolvedAccountId = resolvedAccountId,
                    reporterActor = reporterActor,
                    nowMs = nowMs,
                )
            val filingRecord =
                ReportedIssueTrackerFilingRecord(
                    sourceType = scope.sourceType,
                    sourceInstanceId = scope.sourceInstanceId,
                    serverId = scope.serverId,
                    filingRef = filingRef,
                    issueId = null,
                    siloIssueId = siloIssueId,
                    state = ReportedIssueTrackerFilingState.FILED,
                    settledAtMs = null,
                    createdAtMs = nowMs,
                )

            when (val attempt = reportedIssueRepository.fileTrackerIssue(filingRecord, candidateRecord).bind()) {
                is TrackerFilingAttemptResult.Settled ->
                    IssueTrackerCreateResult(
                        outcome = "held",
                        message = "Filing reference '$filingRef' was already settled by FindIssue.",
                        nothingFiled = true,
                    )

                is TrackerFilingAttemptResult.Existing ->
                    IssueTrackerCreateResult(
                        outcome = "found",
                        externalId = attempt.issue.id,
                        externalUrl = buildIssueExternalUrl(scope.receiverBaseUrl, attempt.issue.id),
                        status = toTrackerWireStatus(attempt.issue.status),
                    )

                is TrackerFilingAttemptResult.Created -> {
                    val persisted = attempt.issue
                    ensureSourceStatusAndAdjustCounts(
                        scope = scope,
                        previousStatus = null,
                        nextStatus = persisted.status,
                        nowMs = nowMs,
                    ).bind()
                    if (persisted.status == CanonicalIssueStatus.OPEN) {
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
                        outcome = "created",
                        externalId = persisted.id,
                        externalUrl = buildIssueExternalUrl(scope.receiverBaseUrl, persisted.id),
                        status = toTrackerWireStatus(persisted.status),
                    )
                }
            }
        }

    private data class ExtractedTrackerExternalIds(
        val tmdbId: Long?,
        val tvdbId: Long?,
        val imdbId: String?,
    )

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
                displayName = r.displayName?.trim()?.take(MAX_TRACKER_AUTHOR_LABEL_LENGTH)?.takeIf(String::isNotEmpty),
                email = r.email?.trim()?.take(MAX_TRACKER_EMAIL_LENGTH)?.takeIf(String::isNotEmpty),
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
        resolvedEntityId: Long?,
        resolvedUserId: String?,
        resolvedAccountId: String?,
        reporterActor: CanonicalActorRef?,
        nowMs: Long,
    ): ReportedIssueCacheRecord {
        val createdMs = input.createdAtMs?.takeIf { it > 0L } ?: nowMs
        val cleanMessage = extractTrackerReporterDescription(input.message)
        val version = buildCanonicalVersion(input.versionLabel, input.version)
        val initialReport =
            buildInitialReport(
                siloIssueId = siloIssueId,
                reporterActor = reporterActor,
                message = cleanMessage,
                positionMs = input.positionMs,
                playbackSessionId = input.playbackSessionId,
                createdMs = createdMs,
            )
        val detail =
            ReportedIssueDetailPayload(
                detailFetched = true,
                version = version,
                reports = listOfNotNull(initialReport),
            )
        return ReportedIssueCacheRecord(
            id = idGenerator(),
            sourceType = scope.sourceType,
            sourceInstanceId = scope.sourceInstanceId,
            serverId = scope.serverId,
            externalIssueId = siloIssueId,
            revision = null,
            status = CanonicalIssueStatus.OPEN,
            category = CanonicalIssueCategory.parse(input.category),
            mediaType = mediaType,
            title = input.title?.trim()?.takeIf(String::isNotEmpty),
            episodeTitle = input.episodeTitle?.trim()?.takeIf(String::isNotEmpty),
            year = input.year?.takeIf { it > 0 },
            seasonNumber = input.seasonNumber?.takeIf { it >= 0 },
            episodeNumber = input.episodeNumber?.takeIf { it >= 0 },
            tmdbId = extIds.tmdbId,
            tvdbId = extIds.tvdbId,
            imdbId = extIds.imdbId,
            sourceContentId = null,
            sourceSeriesId = null,
            mediaEntityId = resolvedEntityId,
            miruUserId = resolvedUserId,
            miruAccountId = resolvedAccountId,
            reporterDisplayName = reporterActor?.displayName,
            reportCount = 1,
            summaryText = cleanMessage.takeIf(String::isNotEmpty),
            resolutionNote = null,
            mirroredProviderHint = null,
            mirroredExternalId = null,
            mirroredExternalUrl = null,
            playbackSessionId = input.playbackSessionId?.trim()?.takeIf(String::isNotEmpty),
            detail = detail,
            reportedAtMs = createdMs,
            updatedAtMs = maxOf(createdMs, nowMs),
            resolvedAtMs = null,
            firstSeenAtMs = nowMs,
            syncedAtMs = nowMs,
            filingRef = filingRef,
            statusGeneration = 0L,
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

            when (
                val result =
                    reportedIssueRepository
                        .settleOrFindTrackerFiling(
                            sourceType = scope.sourceType,
                            sourceInstanceId = scope.sourceInstanceId,
                            serverId = scope.serverId,
                            filingRef = filingRef,
                            siloIssueId = siloIssueId,
                            nowMs = clock(),
                        ).bind()
            ) {
                is TrackerFindAttemptResult.Found ->
                    IssueTrackerFindResult(
                        outcome = "found",
                        externalId = result.issue.id,
                        externalUrl = buildIssueExternalUrl(scope.receiverBaseUrl, result.issue.id),
                        status = toTrackerWireStatus(result.issue.status),
                    )
                is TrackerFindAttemptResult.NotFound ->
                    IssueTrackerFindResult(outcome = "not_found")
            }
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
            val mutation =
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

            if (mutation.applied && mutation.previousStatus != mutation.record.status) {
                ensureSourceStatusAndAdjustCounts(
                    scope = scope,
                    previousStatus = mutation.previousStatus,
                    nextStatus = mutation.record.status,
                    nowMs = nowMs,
                ).bind()
            }

            IssueTrackerSetStatusResult(
                outcome = "done",
                status = toTrackerWireStatus(mutation.record.status),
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
            if (
                siloMessageId.isEmpty() ||
                siloMessageId.length > MAX_SILO_ISSUE_ID_LENGTH ||
                containsDisallowedControlChar(siloMessageId)
            ) {
                return@either IssueTrackerPostMessageResult(
                    outcome = "rejected",
                    message = "silo_message_id must be between 1 and $MAX_SILO_ISSUE_ID_LENGTH valid characters.",
                )
            }
            val body = input.body.trim()
            if (
                body.isEmpty() ||
                body.length > MAX_TRACKER_MESSAGE_BODY ||
                containsDisallowedControlChar(body, allowMultiline = true)
            ) {
                return@either IssueTrackerPostMessageResult(
                    outcome = "rejected",
                    message = "Message body must be between 1 and $MAX_TRACKER_MESSAGE_BODY valid characters.",
                )
            }
            val rawAuthorRole = input.authorRole.trim().lowercase(Locale.ROOT)
            val authorRole =
                when {
                    rawAuthorRole.isEmpty() -> "reporter"
                    rawAuthorRole in VALID_TRACKER_AUTHOR_ROLES -> rawAuthorRole
                    else ->
                        return@either IssueTrackerPostMessageResult(
                            outcome = "rejected",
                            message = "authorRole must be one of 'admin', 'reporter', or 'system'.",
                        )
                }
            val rawAuthorLabel = input.authorDisplayName?.trim()?.takeIf(String::isNotEmpty)
            if (rawAuthorLabel != null &&
                (rawAuthorLabel.length > MAX_TRACKER_AUTHOR_LABEL_LENGTH || containsDisallowedControlChar(rawAuthorLabel))
            ) {
                return@either IssueTrackerPostMessageResult(
                    outcome = "rejected",
                    message = "authorDisplayName must be at most $MAX_TRACKER_AUTHOR_LABEL_LENGTH valid characters.",
                )
            }

            val nowMs = clock()
            val createdAtMs = input.createdAtMs?.takeIf { it > 0L } ?: nowMs
            val (persistedMsg, wasInserted) =
                reportedIssueRepository
                    .insertOrGetTrackerMessage(
                        ReportedIssueTrackerMessageRecord(
                            externalMessageId = idGenerator(),
                            issueId = issue.id,
                            sourceType = scope.sourceType,
                            sourceInstanceId = scope.sourceInstanceId,
                            direction = ReportedIssueTrackerMessageDirection.INBOUND,
                            siloMessageId = siloMessageId,
                            siloSeq = input.seq.takeIf { it > 0L },
                            authorRole = authorRole,
                            authorLabel = rawAuthorLabel,
                            body = body,
                            reporterVisible = true,
                            createdAtMs = createdAtMs,
                        ),
                    ).bind()

            if (!wasInserted) {
                return@either IssueTrackerPostMessageResult(
                    outcome = "found",
                    externalMessageId = persistedMsg.externalMessageId,
                )
            }

            reportedIssueRepository
                .touchIssueUpdatedAt(
                    issueId = issue.id,
                    updatedAtMs = maxOf(createdAtMs, nowMs),
                    syncedAtMs = nowMs,
                ).map {}
                .bind()

            IssueTrackerPostMessageResult(
                outcome = "posted",
                externalMessageId = persistedMsg.externalMessageId,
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
            ensure(limit in 1..MAX_TRACKER_MESSAGES_PAGE) {
                MiruError.ValidationError(
                    message = "limit must be between 1 and $MAX_TRACKER_MESSAGES_PAGE",
                    fieldErrors = mapOf("limit" to "must be between 1 and $MAX_TRACKER_MESSAGES_PAGE"),
                )
            }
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

            if (afterCursorId > 0L) {
                val maxCursorId = reportedIssueRepository.getMaxTrackerMessageCursorId(issue.id).bind() ?: 0L
                if (afterCursorId > maxCursorId) {
                    return@either IssueTrackerGetMessagesResult(
                        outcome = "cursor_expired",
                        resumeCursor = "0",
                        message = "Cursor '$afterCursorId' is ahead of stored message history; resume from cursor 0.",
                    )
                }
            }

            // Return only Miru-authored OUTBOUND messages so Silo never receives its own relayed
            // PostMessage comments back as echoes.
            val rows =
                reportedIssueRepository
                    .findTrackerMessagesAfterCursor(
                        issueId = issue.id,
                        afterCursorId = afterCursorId,
                        limit = limit,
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
            ensure(sourceType == "silo") {
                MiruError.Forbidden(
                    "Native issue tracker receiver only accepts endpoints bound to a Silo server (got '$sourceType').",
                )
            }
            val sourceInstanceId =
                endpoint.sourceInstanceId?.trim()?.takeIf(String::isNotEmpty)
                    ?: raise(
                        MiruError.Forbidden(
                            "Inbound webhook endpoint '${endpoint.name}' must be bound to a specific media server instance.",
                        ),
                    )
            val server =
                mediaServerRepository.findById(sourceInstanceId).bind()
                    ?: raise(
                        MiruError.Forbidden(
                            "Bound media server '$sourceInstanceId' for endpoint '${endpoint.name}' no longer exists.",
                        ),
                    )
            ensure(server.serverType.equals(sourceType, ignoreCase = true)) {
                MiruError.Forbidden(
                    "Inbound webhook endpoint '${endpoint.name}' sourceType '$sourceType' does not match bound server type.",
                )
            }
            val settings = reportedIssueRepository.findSourceSettings(sourceType, sourceInstanceId).bind()
            ensure(settings?.enabled != false) {
                MiruError.Forbidden(
                    "Reported issues are disabled for '${server.name}' in Admin -> Integrations.",
                )
            }
            BoundTrackerScope(
                sourceType = sourceType,
                sourceInstanceId = sourceInstanceId,
                serverId = server.id,
                sourceDisplayName = server.name,
                receiverBaseUrl = CanonicalExternalUrl.normalizeBaseUrl(endpoint.receiverBaseUrl),
            )
        }

    private suspend fun ensureSourceStatusAndAdjustCounts(
        scope: BoundTrackerScope,
        previousStatus: CanonicalIssueStatus?,
        nextStatus: CanonicalIssueStatus,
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
                            effectiveDecisions = emptySet(),
                            openCount = if (nextStatus == CanonicalIssueStatus.OPEN) 1 else 0,
                            resolvedCount = if (nextStatus == CanonicalIssueStatus.RESOLVED) 1 else 0,
                            dismissedCount = if (nextStatus == CanonicalIssueStatus.DISMISSED) 1 else 0,
                            lastSyncedAtMs = nowMs,
                        ),
                    ).map {}
                    .bind()
                return@either
            }
            if (existing.accessMode == CanonicalAccessMode.COUNTS_ONLY || previousStatus == nextStatus) {
                return@either
            }
            var open = existing.openCount
            var resolved = existing.resolvedCount
            var dismissed = existing.dismissedCount
            when (previousStatus) {
                CanonicalIssueStatus.OPEN -> open = open?.let { (it - 1).coerceAtLeast(0) }
                CanonicalIssueStatus.RESOLVED -> resolved = resolved?.let { (it - 1).coerceAtLeast(0) }
                CanonicalIssueStatus.DISMISSED -> dismissed = dismissed?.let { (it - 1).coerceAtLeast(0) }
                null -> Unit
            }
            when (nextStatus) {
                CanonicalIssueStatus.OPEN -> open = open?.let { it + 1 }
                CanonicalIssueStatus.RESOLVED -> resolved = resolved?.let { it + 1 }
                CanonicalIssueStatus.DISMISSED -> dismissed = dismissed?.let { it + 1 }
            }
            reportedIssueRepository
                .upsertSourceStatus(
                    existing.copy(
                        openCount = open,
                        resolvedCount = resolved,
                        dismissedCount = dismissed,
                    ),
                ).map {}
                .bind()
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
            ensure(
                trimmed.isNotEmpty() &&
                    trimmed.length <= MAX_SILO_ISSUE_ID_LENGTH &&
                    !containsDisallowedControlChar(trimmed),
            ) {
                MiruError.ValidationError(
                    message = "siloIssueId must be between 1 and $MAX_SILO_ISSUE_ID_LENGTH valid characters",
                    fieldErrors = mapOf("siloIssueId" to "must be 1..$MAX_SILO_ISSUE_ID_LENGTH valid characters"),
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
            ensure(candidate.length <= MAX_FILING_REF_LENGTH && !containsDisallowedControlChar(candidate)) {
                MiruError.ValidationError(
                    message = "filingRef must be at most $MAX_FILING_REF_LENGTH valid characters",
                    fieldErrors = mapOf("filingRef" to "must be at most $MAX_FILING_REF_LENGTH valid characters"),
                )
            }
            candidate
        }

    @Suppress("CyclomaticComplexMethod")
    private fun validateCreateInputBounds(input: IssueTrackerCreateInput): Either<MiruError.ValidationError, Unit> =
        either {
            val trimmedMessage = input.message.trim()
            ensure(
                trimmedMessage.length <= MAX_TRACKER_MESSAGE_BODY &&
                    !containsDisallowedControlChar(trimmedMessage, allowMultiline = true),
            ) {
                MiruError.ValidationError(
                    message = "message must be at most $MAX_TRACKER_MESSAGE_BODY valid characters",
                    fieldErrors = mapOf("message" to "must be at most $MAX_TRACKER_MESSAGE_BODY valid characters"),
                )
            }
            val trimmedTitle = input.title?.trim()
            ensure((trimmedTitle?.length ?: 0) <= MAX_TRACKER_TITLE_LENGTH && !containsDisallowedControlChar(trimmedTitle)) {
                MiruError.ValidationError(
                    message = "title must be at most $MAX_TRACKER_TITLE_LENGTH valid characters",
                    fieldErrors = mapOf("title" to "must be at most $MAX_TRACKER_TITLE_LENGTH valid characters"),
                )
            }
            val trimmedEpTitle = input.episodeTitle?.trim()
            ensure((trimmedEpTitle?.length ?: 0) <= MAX_TRACKER_TITLE_LENGTH && !containsDisallowedControlChar(trimmedEpTitle)) {
                MiruError.ValidationError(
                    message = "episodeTitle must be at most $MAX_TRACKER_TITLE_LENGTH valid characters",
                    fieldErrors = mapOf("episodeTitle" to "must be at most $MAX_TRACKER_TITLE_LENGTH valid characters"),
                )
            }
            val trimmedVerLabel = input.versionLabel?.trim()
            ensure(
                (trimmedVerLabel?.length ?: 0) <= MAX_TRACKER_VERSION_LABEL_LENGTH &&
                    !containsDisallowedControlChar(trimmedVerLabel),
            ) {
                MiruError.ValidationError(
                    message = "versionLabel must be at most $MAX_TRACKER_VERSION_LABEL_LENGTH valid characters",
                    fieldErrors = mapOf("versionLabel" to "must be at most $MAX_TRACKER_VERSION_LABEL_LENGTH valid characters"),
                )
            }
            val trimmedSessionId = input.playbackSessionId?.trim()
            ensure(
                (trimmedSessionId?.length ?: 0) <= MAX_TRACKER_SESSION_ID_LENGTH &&
                    !containsDisallowedControlChar(trimmedSessionId),
            ) {
                MiruError.ValidationError(
                    message = "playbackSessionId must be at most $MAX_TRACKER_SESSION_ID_LENGTH valid characters",
                    fieldErrors = mapOf("playbackSessionId" to "must be at most $MAX_TRACKER_SESSION_ID_LENGTH valid characters"),
                )
            }
            ensure(input.ids.size <= MAX_TRACKER_EXTERNAL_IDS_COUNT && input.episodeIds.size <= MAX_TRACKER_EXTERNAL_IDS_COUNT) {
                MiruError.ValidationError(
                    message = "ids maps must contain at most $MAX_TRACKER_EXTERNAL_IDS_COUNT entries",
                    fieldErrors = mapOf("ids" to "must contain at most $MAX_TRACKER_EXTERNAL_IDS_COUNT entries"),
                )
            }
            val allExternalEntries = input.ids.entries.asSequence() + input.episodeIds.entries.asSequence()
            ensure(
                allExternalEntries.all { (k, v) ->
                    k.length <= MAX_TRACKER_EXTERNAL_ID_VALUE_LENGTH &&
                        v.length <= MAX_TRACKER_EXTERNAL_ID_VALUE_LENGTH &&
                        !containsDisallowedControlChar(k) &&
                        !containsDisallowedControlChar(v)
                },
            ) {
                MiruError.ValidationError(
                    message = "external id entries must be at most $MAX_TRACKER_EXTERNAL_ID_VALUE_LENGTH valid characters",
                    fieldErrors = mapOf("ids" to "keys and values must be at most $MAX_TRACKER_EXTERNAL_ID_VALUE_LENGTH valid characters"),
                )
            }
        }

    private fun containsDisallowedControlChar(
        raw: String?,
        allowMultiline: Boolean = false,
    ): Boolean {
        if (raw.isNullOrEmpty()) return false
        return raw.any { ch ->
            ch == '\u0000' ||
                (ch.isISOControl() && (!allowMultiline || (ch != '\n' && ch != '\r' && ch != '\t')))
        }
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
            edition = version?.edition?.trim()?.take(MAX_TRACKER_VERSION_LABEL_LENGTH)?.takeIf(String::isNotEmpty),
            resolution = version?.resolution?.trim()?.take(MAX_TRACKER_VERSION_LABEL_LENGTH)?.takeIf(String::isNotEmpty),
            videoCodec = version?.videoCodec?.trim()?.take(MAX_TRACKER_VERSION_LABEL_LENGTH)?.takeIf(String::isNotEmpty),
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

    private fun buildIssueExternalUrl(
        receiverBaseUrl: String?,
        issueId: String,
    ): String? {
        val safeBase = CanonicalExternalUrl.normalizeBaseUrl(receiverBaseUrl) ?: return null
        return "$safeBase/issues?issue=${CanonicalExternalUrl.encodeComponent(issueId)}"
    }

    private fun toTrackerWireStatus(status: CanonicalIssueStatus): String =
        if (status == CanonicalIssueStatus.OPEN) "open" else "resolved"
}

/**
 * Strips Silo's deterministic `composeTrackerMessage` metadata tail
 * (`<Category>: <subject>\n[Version/At/Playback]\nReported ... via Silo.\nSilo issue <id>`)
 * from incoming `issue_tracker.v1` messages so Miru displays only the reporter's text alongside
 * its own structured media/version/reporter fields. Non-Silo or plain messages are returned trimmed.
 */
internal fun extractTrackerReporterDescription(rawMessage: String): String {
    val normalized = rawMessage.replace("\r\n", "\n").replace('\r', '\n').trim()
    if (normalized.isEmpty()) return ""
    val lines = normalized.split('\n')
    if (!SILO_ISSUE_MARKER_LINE_REGEX.matches(lines.last().trim())) return normalized

    val bodyEnd = lines.lastIndex
    val footerStart = findSiloMetadataFooterStart(lines, bodyEnd)
    return if (footerStart != null) {
        lines.subList(0, footerStart).joinToString("\n").trim()
    } else if (bodyEnd > 0 && lines[bodyEnd - 1].trimEnd().endsWith(SILO_TRUNCATION_ELLIPSIS)) {
        lines.subList(0, bodyEnd).joinToString("\n").trim()
    } else {
        normalized
    }
}

private fun findSiloMetadataFooterStart(
    lines: List<String>,
    bodyEnd: Int,
): Int? {
    var idx = bodyEnd - 1
    if (idx >= 0 && SILO_REPORTED_LINE_REGEX.matches(lines[idx].trim())) {
        idx--
    }
    while (idx >= 0 && SILO_METADATA_DETAIL_PREFIXES.any { lines[idx].startsWith(it) }) {
        idx--
    }
    if (isSiloMetadataHeaderAt(lines, idx)) return idx

    // Handle plugin-side UTF-16 truncation that clipped lines inside the Silo metadata block
    // while preserving the trailing `Silo issue <id>` marker line.
    if (bodyEnd > 0 && lines[bodyEnd - 1].trimEnd().endsWith(SILO_TRUNCATION_ELLIPSIS)) {
        for (candidate in (bodyEnd - 1) downTo 0) {
            if (!isSiloMetadataHeaderAt(lines, candidate)) continue
            val middleOk =
                ((candidate + 1) until (bodyEnd - 1)).all { lineIdx ->
                    val line = lines[lineIdx]
                    SILO_METADATA_DETAIL_PREFIXES.any { line.startsWith(it) } ||
                        SILO_REPORTED_LINE_REGEX.matches(line.trim())
                }
            if (middleOk) return candidate
        }
    }
    return null
}

private fun isSiloMetadataHeaderAt(
    lines: List<String>,
    index: Int,
): Boolean =
    index >= 0 &&
        SILO_METADATA_HEADER_PREFIXES.any { lines[index].startsWith(it) } &&
        (index == 0 || lines[index - 1].isBlank())
