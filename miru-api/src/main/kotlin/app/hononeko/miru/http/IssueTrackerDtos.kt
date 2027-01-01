package app.hononeko.miru.http

import app.hononeko.miru.service.IssueTrackerCreateInput
import app.hononeko.miru.service.IssueTrackerCreateResult
import app.hononeko.miru.service.IssueTrackerFindResult
import app.hononeko.miru.service.IssueTrackerGetMessagesResult
import app.hononeko.miru.service.IssueTrackerOutboundMessage
import app.hononeko.miru.service.IssueTrackerPostMessageInput
import app.hononeko.miru.service.IssueTrackerPostMessageResult
import app.hononeko.miru.service.IssueTrackerReporterInput
import app.hononeko.miru.service.IssueTrackerSetStatusInput
import app.hononeko.miru.service.IssueTrackerSetStatusResult
import app.hononeko.miru.service.IssueTrackerStateItem
import app.hononeko.miru.service.IssueTrackerTestConnectionResult
import app.hononeko.miru.service.IssueTrackerVersionInput
import kotlinx.serialization.Serializable

@Serializable
data class IssueTrackerReporterDto(
    val displayName: String? = null,
    val email: String? = null,
)

@Serializable
data class IssueTrackerVersionDto(
    val resolution: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val dynamicRange: String? = null,
    val videoCodec: String? = null,
    val edition: String? = null,
    val libraryId: String? = null,
    val libraryName: String? = null,
)

@Serializable
data class CreateTrackerIssueRequestDto(
    val siloIssueId: String,
    val filingRef: String? = null,
    val targetKind: String,
    val title: String? = null,
    val year: Int? = null,
    val ids: Map<String, String> = emptyMap(),
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val episodeTitle: String? = null,
    val episodeIds: Map<String, String> = emptyMap(),
    val episodeAirDate: String? = null,
    val numbering: String? = null,
    val category: String = "other",
    val versionLabel: String? = null,
    val version: IssueTrackerVersionDto? = null,
    val message: String = "",
    val reporter: IssueTrackerReporterDto? = null,
    val playbackSessionId: String? = null,
    val positionMs: Long? = null,
    val createdAtMs: Long? = null,
    val filingUnconfirmed: Boolean = false,
)

@Serializable
data class CreateTrackerIssueResponseDto(
    val outcome: String,
    val externalId: String? = null,
    val externalUrl: String? = null,
    val status: String? = null,
    val message: String? = null,
    val retryAfterSeconds: Int? = null,
    val nothingFiled: Boolean = false,
)

@Serializable
data class FindTrackerIssueResponseDto(
    val outcome: String,
    val externalId: String? = null,
    val externalUrl: String? = null,
    val status: String? = null,
    val message: String? = null,
    val retryAfterSeconds: Int? = null,
)

@Serializable
data class GetTrackerIssuesRequestDto(
    val externalIds: List<String>,
)

@Serializable
data class TrackerIssueStateDto(
    val externalId: String,
    val outcome: String,
    val status: String? = null,
    val updatedAtMs: Long? = null,
    val message: String? = null,
    val statusGeneration: Long = 0L,
    val note: String? = null,
)

@Serializable
data class GetTrackerIssuesResponseDto(
    val states: List<TrackerIssueStateDto>,
)

@Serializable
data class SetTrackerIssueStatusRequestDto(
    val status: String,
    val generation: Long = 0L,
    val operationId: String? = null,
)

@Serializable
data class SetTrackerIssueStatusResponseDto(
    val outcome: String,
    val status: String? = null,
    val message: String? = null,
    val retryAfterSeconds: Int? = null,
)

@Serializable
data class PostTrackerMessageRequestDto(
    val siloMessageId: String,
    val seq: Long = 0L,
    val authorRole: String = "reporter",
    val authorDisplayName: String? = null,
    val body: String,
    val createdAtMs: Long? = null,
)

@Serializable
data class PostTrackerMessageResponseDto(
    val outcome: String,
    val externalMessageId: String? = null,
    val message: String? = null,
    val retryAfterSeconds: Int? = null,
)

@Serializable
data class TrackerInboundMessageDto(
    val externalMessageId: String,
    val body: String,
    val createdAtMs: Long,
    val authorLabel: String? = null,
    val reporterVisible: Boolean = true,
    val siloMessageId: String? = null,
)

@Serializable
data class GetTrackerMessagesResponseDto(
    val outcome: String,
    val messages: List<TrackerInboundMessageDto> = emptyList(),
    val nextCursor: String? = null,
    val resumeCursor: String? = null,
    val message: String? = null,
    val retryAfterSeconds: Int? = null,
)

@Serializable
data class IssueTrackerTestResponseDto(
    val ok: Boolean,
    val message: String,
    val sourceType: String,
    val sourceInstanceId: String,
)

fun CreateTrackerIssueRequestDto.toInput(): IssueTrackerCreateInput =
    IssueTrackerCreateInput(
        siloIssueId = siloIssueId,
        filingRef = filingRef,
        targetKind = targetKind,
        title = title,
        year = year,
        ids = ids,
        seasonNumber = seasonNumber,
        episodeNumber = episodeNumber,
        episodeTitle = episodeTitle,
        episodeIds = episodeIds,
        episodeAirDate = episodeAirDate,
        numbering = numbering,
        category = category,
        versionLabel = versionLabel,
        version =
            version?.let {
                IssueTrackerVersionInput(
                    resolution = it.resolution,
                    width = it.width,
                    height = it.height,
                    dynamicRange = it.dynamicRange,
                    videoCodec = it.videoCodec,
                    edition = it.edition,
                    libraryId = it.libraryId,
                    libraryName = it.libraryName,
                )
            },
        message = message,
        reporter =
            reporter?.let {
                IssueTrackerReporterInput(
                    displayName = it.displayName,
                    email = it.email,
                )
            },
        playbackSessionId = playbackSessionId,
        positionMs = positionMs,
        createdAtMs = createdAtMs,
        filingUnconfirmed = filingUnconfirmed,
    )

fun IssueTrackerCreateResult.toResponse(): CreateTrackerIssueResponseDto =
    CreateTrackerIssueResponseDto(
        outcome = outcome,
        externalId = externalId,
        externalUrl = externalUrl,
        status = status,
        message = message,
        retryAfterSeconds = retryAfterSeconds,
        nothingFiled = nothingFiled,
    )

fun IssueTrackerFindResult.toResponse(): FindTrackerIssueResponseDto =
    FindTrackerIssueResponseDto(
        outcome = outcome,
        externalId = externalId,
        externalUrl = externalUrl,
        status = status,
        message = message,
        retryAfterSeconds = retryAfterSeconds,
    )

fun IssueTrackerStateItem.toDto(): TrackerIssueStateDto =
    TrackerIssueStateDto(
        externalId = externalId,
        outcome = outcome,
        status = status,
        updatedAtMs = updatedAtMs,
        message = message,
        statusGeneration = statusGeneration,
        note = note,
    )

fun SetTrackerIssueStatusRequestDto.toInput(): IssueTrackerSetStatusInput =
    IssueTrackerSetStatusInput(
        status = status,
        generation = generation,
        operationId = operationId,
    )

fun IssueTrackerSetStatusResult.toResponse(): SetTrackerIssueStatusResponseDto =
    SetTrackerIssueStatusResponseDto(
        outcome = outcome,
        status = status,
        message = message,
        retryAfterSeconds = retryAfterSeconds,
    )

fun PostTrackerMessageRequestDto.toInput(): IssueTrackerPostMessageInput =
    IssueTrackerPostMessageInput(
        siloMessageId = siloMessageId,
        seq = seq,
        authorRole = authorRole,
        authorDisplayName = authorDisplayName,
        body = body,
        createdAtMs = createdAtMs,
    )

fun IssueTrackerPostMessageResult.toResponse(): PostTrackerMessageResponseDto =
    PostTrackerMessageResponseDto(
        outcome = outcome,
        externalMessageId = externalMessageId,
        message = message,
        retryAfterSeconds = retryAfterSeconds,
    )

fun IssueTrackerOutboundMessage.toDto(): TrackerInboundMessageDto =
    TrackerInboundMessageDto(
        externalMessageId = externalMessageId,
        body = body,
        createdAtMs = createdAtMs,
        authorLabel = authorLabel,
        reporterVisible = reporterVisible,
        siloMessageId = siloMessageId,
    )

fun IssueTrackerGetMessagesResult.toResponse(): GetTrackerMessagesResponseDto =
    GetTrackerMessagesResponseDto(
        outcome = outcome,
        messages = messages.map { it.toDto() },
        nextCursor = nextCursor,
        resumeCursor = resumeCursor,
        message = message,
        retryAfterSeconds = retryAfterSeconds,
    )

fun IssueTrackerTestConnectionResult.toResponse(): IssueTrackerTestResponseDto =
    IssueTrackerTestResponseDto(
        ok = ok,
        message = message,
        sourceType = sourceType,
        sourceInstanceId = sourceInstanceId,
    )
