package app.hononeko.miru.service

/**
 * Domain models for Miru's native `issue_tracker.v1` + `IssueTrackerMessages` receiver contract
 * backing optional companion plugins such as `silo-plugin-miru` (MRU-380).
 *
 * Intentionally omits any server filesystem path (`library_root` is never accepted or persisted).
 */
data class IssueTrackerReporterInput(
    val displayName: String? = null,
    val email: String? = null,
)

data class IssueTrackerVersionInput(
    val resolution: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val dynamicRange: String? = null,
    val videoCodec: String? = null,
    val edition: String? = null,
    val libraryId: String? = null,
    val libraryName: String? = null,
)

data class IssueTrackerCreateInput(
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
    val version: IssueTrackerVersionInput? = null,
    val message: String = "",
    val reporter: IssueTrackerReporterInput? = null,
    val playbackSessionId: String? = null,
    val positionMs: Long? = null,
    val createdAtMs: Long? = null,
    val filingUnconfirmed: Boolean = false,
)

data class IssueTrackerCreateResult(
    val outcome: String,
    val externalId: String? = null,
    val externalUrl: String? = null,
    val status: String? = null,
    val message: String? = null,
    val retryAfterSeconds: Int? = null,
    val nothingFiled: Boolean = false,
)

data class IssueTrackerFindResult(
    val outcome: String,
    val externalId: String? = null,
    val externalUrl: String? = null,
    val status: String? = null,
    val message: String? = null,
    val retryAfterSeconds: Int? = null,
)

data class IssueTrackerStateItem(
    val externalId: String,
    val outcome: String,
    val status: String? = null,
    val updatedAtMs: Long? = null,
    val message: String? = null,
    val statusGeneration: Long = 0L,
    val note: String? = null,
)

data class IssueTrackerSetStatusInput(
    val status: String,
    val generation: Long = 0L,
    val operationId: String? = null,
)

data class IssueTrackerSetStatusResult(
    val outcome: String,
    val status: String? = null,
    val message: String? = null,
    val retryAfterSeconds: Int? = null,
)

data class IssueTrackerPostMessageInput(
    val siloMessageId: String,
    val seq: Long = 0L,
    val authorRole: String = "reporter",
    val authorDisplayName: String? = null,
    val body: String,
    val createdAtMs: Long? = null,
)

data class IssueTrackerPostMessageResult(
    val outcome: String,
    val externalMessageId: String? = null,
    val message: String? = null,
    val retryAfterSeconds: Int? = null,
)

data class IssueTrackerOutboundMessage(
    val externalMessageId: String,
    val body: String,
    val createdAtMs: Long,
    val authorLabel: String? = null,
    val reporterVisible: Boolean,
    val siloMessageId: String? = null,
)

data class IssueTrackerGetMessagesResult(
    val outcome: String,
    val messages: List<IssueTrackerOutboundMessage> = emptyList(),
    val nextCursor: String? = null,
    val resumeCursor: String? = null,
    val message: String? = null,
    val retryAfterSeconds: Int? = null,
)

data class IssueTrackerTestConnectionResult(
    val ok: Boolean,
    val message: String,
    val sourceType: String,
    val sourceInstanceId: String,
)
