package app.hononeko.miru.webhook

import app.hononeko.miru.persistence.model.GuardrailRuleType
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.TerminationAuditSource
import app.hononeko.miru.persistence.model.WebhookEventType
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import app.hononeko.miru.session.event.StopReason
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.maps.shouldNotContainKey
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe

class WebhookEventPayloadTest :
    FunSpec({
        val target =
            WebhookTargetRecord(
                id = "wh-1",
                name = "Hook",
                url = "http://hooks.local/ev",
                subscribedEvents = WebhookEventType.entries,
                createdAtMs = 1L,
                updatedAtMs = 1L,
            )
        val minimalSession =
            WebhookSessionPayload(
                sessionKey = "s-1",
                state = "playing",
                mediaType = "movie",
                title = "Dune",
                streamDecision = "direct_play",
            )
        val fullSession =
            minimalSession.copy(
                videoResolution = "4k",
                videoCodec = "hevc",
                transcodeVideoCodec = "h264",
            )
        val media = MediaMetadataRecord(ratingKey = "rk-1", mediaType = "movie", title = "Dune", durationMs = 1_000L)

        test("covers populated and blank/null optional detail fields across WebhookEvent variants") {
            val stalePopulated =
                StaleMediaWebhookItem("rk", "ep", "Pilot", "Show", 2024, 5_000L, "4k", addedAtMs = 1L, daysSinceAdded = 30L).toJsonObject()
            stalePopulated shouldContainKey "grandparentTitle"
            stalePopulated shouldContainKey "year"
            stalePopulated shouldContainKey "fileSizeBytes"
            stalePopulated shouldContainKey "videoResolution"

            val staleBlank =
                StaleMediaWebhookItem("rk", "ep", "Pilot", "  ", null, null, "  ", addedAtMs = 1L, daysSinceAdded = 30L).toJsonObject()
            staleBlank shouldNotContainKey "grandparentTitle"
            staleBlank shouldNotContainKey "year"
            staleBlank shouldNotContainKey "fileSizeBytes"
            staleBlank shouldNotContainKey "videoResolution"

            // TranscodeStarted with null vs populated video fields
            WebhookEvent
                .TranscodeStarted("s1", "u1", "sk", "rk", minimalSession, false, 1L)
                .detailsFor(target)
                .shouldNotBeNull() shouldNotContainKey "videoResolution"
            val tsFull = WebhookEvent.TranscodeStarted("s1", "u1", "sk", "rk", fullSession, true, 1L).detailsFor(target).shouldNotBeNull()
            tsFull shouldContainKey "videoResolution"
            tsFull shouldContainKey "videoCodec"
            tsFull shouldContainKey "transcodeVideoCodec"

            // StreamTerminateFailed with & without ruleType
            WebhookEvent
                .StreamTerminateFailed(
                    "s1",
                    "u1",
                    "sk",
                    "rk",
                    minimalSession,
                    "stop",
                    TerminationAuditSource.MANUAL,
                    null,
                    "admin",
                    "err",
                    1L,
                ).detailsFor(target) shouldNotContainKey "ruleType"
            WebhookEvent
                .StreamTerminateFailed(
                    "s1",
                    "u1",
                    "sk",
                    "rk",
                    minimalSession,
                    "4k",
                    TerminationAuditSource.GUARDRAIL,
                    GuardrailRuleType.TRANSCODE_4K,
                    "system",
                    "err",
                    1L,
                ).detailsFor(target) shouldContainKey "ruleType"

            // Server events with null serverId cooldownScope fallback
            WebhookEvent.ServerUnreachable(null, 2, "down", 1L).cooldownScope shouldBe "media_server"
            WebhookEvent.ServerRealtimeDegraded(null, "BACKOFF", 60L, 3, 1L).cooldownScope shouldBe "media_server"
            WebhookEvent.ServerRealtimeRestored(null, 120L, 1L).cooldownScope shouldBe "media_server"

            // PlaybackStarted / Stopped / Paused / Resumed optional fields
            WebhookEvent.PlaybackStarted("s1", "u1", "sk", minimalSession, media, 0L, "  ", "  ", 1L).detailsFor(target).let {
                it shouldNotContainKey "location"
                it shouldNotContainKey "playerMachineId"
            }
            WebhookEvent.PlaybackStarted("s1", "u1", "sk", minimalSession, media, 0L, "wan", "dev-1", 1L).detailsFor(target).let {
                it shouldContainKey "location"
                it shouldContainKey "playerMachineId"
            }

            WebhookEvent
                .PlaybackStopped("s1", "u1", "sk", minimalSession, media, "  ", 0L, 10, 0, 50.0, false, StopReason.EXPLICIT_STOP, 1L)
                .detailsFor(target) shouldNotContainKey "historyId"
            WebhookEvent
                .PlaybackStopped("s1", "u1", "sk", minimalSession, media, "h-1", 0L, 10, 0, 50.0, false, StopReason.EXPLICIT_STOP, 1L)
                .detailsFor(target) shouldContainKey "historyId"

            WebhookEvent
                .PlaybackPaused("s1", "u1", "sk", "rk", minimalSession, "playing", 0L, null, 0, 1L)
                .detailsFor(target) shouldNotContainKey "durationMs"
            WebhookEvent
                .PlaybackPaused("s1", "u1", "sk", "rk", minimalSession, "playing", 0L, 1000L, 5, 1L)
                .detailsFor(target) shouldContainKey "durationMs"
            WebhookEvent
                .PlaybackResumed("s1", "u1", "sk", "rk", minimalSession, "paused", 0L, null, 0, 1L)
                .detailsFor(target) shouldNotContainKey "durationMs"
            WebhookEvent
                .PlaybackResumed("s1", "u1", "sk", "rk", minimalSession, "paused", 0L, 1000L, 5, 1L)
                .detailsFor(target) shouldContainKey "durationMs"

            // LibraryItemAdded with blank vs populated optional fields
            WebhookEvent
                .LibraryItemAdded(
                    serverId = "s1",
                    sectionKey = "sec",
                    sectionTitle = "Movies",
                    mediaType = "movie",
                    ratingKey = "rk",
                    title = "Dune",
                    grandparentTitle = " ",
                    parentTitle = " ",
                    year = null,
                    videoResolution = " ",
                    timestampMs = 1L,
                ).detailsFor(target)
                .let {
                    it shouldNotContainKey "grandparentTitle"
                    it shouldNotContainKey "parentTitle"
                    it shouldNotContainKey "year"
                    it shouldNotContainKey "videoResolution"
                }
            WebhookEvent
                .LibraryItemAdded(
                    serverId = "s1",
                    sectionKey = "sec",
                    sectionTitle = "Movies",
                    mediaType = "episode",
                    ratingKey = "rk",
                    title = "Ep",
                    grandparentTitle = "Show",
                    parentTitle = "S1",
                    year = 2024,
                    videoResolution = "1080",
                    timestampMs = 1L,
                ).detailsFor(target)
                .let {
                    it shouldContainKey "grandparentTitle"
                    it shouldContainKey "parentTitle"
                    it shouldContainKey "year"
                    it shouldContainKey "videoResolution"
                }

            // UserNewDevice with blank vs populated optional fields
            WebhookEvent
                .UserNewDevice(
                    serverId = "s1",
                    userId = "u1",
                    session = minimalSession,
                    playerMachineId = "mach",
                    playerName = " ",
                    playerPlatform = " ",
                    playerProduct = " ",
                    location = " ",
                    timestampMs = 1L,
                ).detailsFor(target)
                .let {
                    it shouldNotContainKey "playerName"
                    it shouldNotContainKey "playerPlatform"
                    it shouldNotContainKey "playerProduct"
                    it shouldNotContainKey "location"
                }
            WebhookEvent
                .UserNewDevice(
                    serverId = "s1",
                    userId = "u1",
                    session = minimalSession,
                    playerMachineId = "mach",
                    playerName = "TV",
                    playerPlatform = "tvOS",
                    playerProduct = "Plex",
                    location = "lan",
                    timestampMs = 1L,
                ).detailsFor(target)
                .let {
                    it shouldContainKey "playerName"
                    it shouldContainKey "playerPlatform"
                    it shouldContainKey "playerProduct"
                    it shouldContainKey "location"
                }

            // AuthUnlinkedUserLogin & AuthRateLimited
            WebhookEvent.AuthUnlinkedUserLogin("a1", "alice", "OIDC", " ", null, 1L).detailsFor(target).let {
                it shouldNotContainKey "email"
                it shouldNotContainKey "emailVerified"
            }
            WebhookEvent.AuthUnlinkedUserLogin("a1", "alice", "OIDC", "a@b.com", true, 1L).detailsFor(target).let {
                it shouldContainKey "email"
                it shouldContainKey "emailVerified"
            }
            WebhookEvent.AuthRateLimited("/login", "ip", "1.2.3.4", " ", 60, 1L).detailsFor(target) shouldNotContainKey "username"
            WebhookEvent.AuthRateLimited("/login", "acct", "1.2.3.4", "alice", 60, 1L).detailsFor(target) shouldContainKey "username"

            // BackupCompleted with blank/empty vs populated optional fields
            WebhookEvent
                .BackupCompleted("b1", "b1.db.gz", "manual", 10L, 20L, "sha", " ", 5L, true, 0, emptyList(), " ", null, null, 1L)
                .detailsFor(target)
                .let {
                    it shouldNotContainKey "schemaVersion"
                    it shouldNotContainKey "storageLocations"
                    it shouldNotContainKey "s3Key"
                    it shouldNotContainKey "encrypted"
                    it shouldNotContainKey "s3PrunedCount"
                }
            WebhookEvent
                .BackupCompleted(
                    "b1",
                    "b1.db.gz",
                    "scheduled",
                    10L,
                    20L,
                    "sha",
                    "65",
                    5L,
                    true,
                    1,
                    listOf("local", "s3"),
                    "miru/b1.db.gz.enc",
                    true,
                    2,
                    1L,
                ).detailsFor(target)
                .let {
                    it shouldContainKey "schemaVersion"
                    it shouldContainKey "storageLocations"
                    it shouldContainKey "s3Key"
                    it shouldContainKey "encrypted"
                    it shouldContainKey "s3PrunedCount"
                }

            // MediaRequestCreated omits optional year & seasons when absent, includes them when present
            WebhookEvent
                .MediaRequestCreated(
                    requestId = "req-1",
                    externalRequestId = "ext-1",
                    sourceType = "seerr",
                    sourceDisplayName = "Seerr",
                    serverId = null,
                    mediaType = "movie",
                    title = "Dune: Part Two",
                    year = null,
                    is4k = true,
                    seasons = emptyList(),
                    requestStatus = "pending",
                    needsApproval = true,
                    requesterName = "Alice",
                    userId = null,
                    timestampMs = 1L,
                ).detailsFor(target)
                .let {
                    it shouldNotContainKey "year"
                    it shouldNotContainKey "seasons"
                    it shouldContainKey "requestId"
                    it shouldContainKey "needsApproval"
                }
            WebhookEvent
                .MediaRequestCreated(
                    requestId = "req-2",
                    externalRequestId = "ext-2",
                    sourceType = "silo",
                    sourceDisplayName = "Home Silo",
                    serverId = "srv-silo",
                    mediaType = "tv",
                    title = "Severance",
                    year = 2025,
                    is4k = false,
                    seasons = listOf(1, 2),
                    requestStatus = "approved",
                    needsApproval = false,
                    requesterName = "Bob",
                    userId = "u-2",
                    timestampMs = 2L,
                ).detailsFor(target)
                .let {
                    it shouldContainKey "year"
                    it shouldContainKey "seasons"
                }

            // MediaRequestFailed omits blank/null outcomeReason, year & seasons; includes them when populated
            WebhookEvent
                .MediaRequestFailed(
                    requestId = "req-3",
                    externalRequestId = "ext-3",
                    sourceType = "seerr",
                    sourceDisplayName = "Seerr",
                    serverId = null,
                    mediaType = "movie",
                    title = "Dune: Part Two",
                    year = null,
                    is4k = false,
                    seasons = emptyList(),
                    requestStatus = "failed",
                    requesterName = "Alice",
                    outcomeReason = "   ",
                    userId = null,
                    timestampMs = 3L,
                ).detailsFor(target)
                .let {
                    it shouldNotContainKey "year"
                    it shouldNotContainKey "seasons"
                    it shouldNotContainKey "outcomeReason"
                    it shouldNotContainKey "needsApproval"
                    it shouldContainKey "requestId"
                }
            WebhookEvent
                .MediaRequestFailed(
                    requestId = "req-4",
                    externalRequestId = "ext-4",
                    sourceType = "silo",
                    sourceDisplayName = "Home Silo",
                    serverId = "srv-silo",
                    mediaType = "tv",
                    title = "Severance",
                    year = 2025,
                    is4k = true,
                    seasons = listOf(2),
                    requestStatus = "failed",
                    requesterName = "Bob",
                    outcomeReason = "  Indexer timeout  ",
                    userId = "u-2",
                    timestampMs = 4L,
                ).detailsFor(target)
                .let {
                    it shouldContainKey "year"
                    it shouldContainKey "seasons"
                    it["outcomeReason"]?.toString() shouldBe "\"Indexer timeout\""
                }

            // MediaRequestAvailable omits optional year & seasons when absent, includes them when present
            WebhookEvent
                .MediaRequestAvailable(
                    requestId = "req-5",
                    externalRequestId = "ext-5",
                    sourceType = "seerr",
                    sourceDisplayName = "Seerr",
                    serverId = null,
                    mediaType = "movie",
                    title = "Arrival",
                    year = null,
                    is4k = false,
                    seasons = emptyList(),
                    requestStatus = "completed",
                    requesterName = "Alice",
                    userId = null,
                    timestampMs = 5L,
                ).detailsFor(target)
                .let {
                    it shouldNotContainKey "year"
                    it shouldNotContainKey "seasons"
                    it shouldNotContainKey "needsApproval"
                    it shouldContainKey "requestId"
                }
            WebhookEvent
                .MediaRequestAvailable(
                    requestId = "req-6",
                    externalRequestId = "ext-6",
                    sourceType = "silo",
                    sourceDisplayName = "Home Silo",
                    serverId = "srv-silo",
                    mediaType = "tv",
                    title = "Andor",
                    year = 2022,
                    is4k = true,
                    seasons = listOf(1),
                    requestStatus = "completed",
                    requesterName = "Bob",
                    userId = "u-2",
                    timestampMs = 6L,
                ).detailsFor(target)
                .let {
                    it shouldContainKey "year"
                    it shouldContainKey "seasons"
                }

            WebhookEventType.fromKey("media_request.failed") shouldBe WebhookEventType.MEDIA_REQUEST_FAILED
            WebhookEventType.fromKey("media_request.available") shouldBe WebhookEventType.MEDIA_REQUEST_AVAILABLE
            WebhookEventType.fromKey("media.issue_reported") shouldBe WebhookEventType.MEDIA_ISSUE_REPORTED

            // MediaIssueReported omits null/blank optional fields
            val minimalIssue =
                WebhookEvent.MediaIssueReported(
                    issueId = "iss-1",
                    externalIssueId = "ext-1",
                    sourceType = "silo",
                    sourceDisplayName = "Home Silo",
                    serverId = "srv-1",
                    mediaType = "movie",
                    title = "Dune",
                    episodeTitle = "  ",
                    year = null,
                    seasonNumber = null,
                    episodeNumber = null,
                    category = "audio",
                    status = "open",
                    reportCount = 1,
                    reporterName = "Alice",
                    summaryText = "   ",
                    userId = "u-1",
                    timestampMs = 7L,
                )
            minimalIssue.cooldownScope shouldBe "iss-1"
            minimalIssue.session shouldBe null
            minimalIssue.detailsFor(target).let {
                it shouldContainKey "issueId"
                it shouldContainKey "externalIssueId"
                it shouldContainKey "category"
                it shouldContainKey "status"
                it shouldContainKey "reportCount"
                it shouldContainKey "reporterName"
                it shouldNotContainKey "episodeTitle"
                it shouldNotContainKey "year"
                it shouldNotContainKey "seasonNumber"
                it shouldNotContainKey "episodeNumber"
                it shouldNotContainKey "summaryText"
            }

            // MediaIssueReported includes populated optional fields
            WebhookEvent
                .MediaIssueReported(
                    issueId = "iss-2",
                    externalIssueId = "ext-2",
                    sourceType = "silo",
                    sourceDisplayName = "Home Silo",
                    serverId = "srv-1",
                    mediaType = "episode",
                    title = "Severance",
                    episodeTitle = "Half Loop",
                    year = 2022,
                    seasonNumber = 1,
                    episodeNumber = 2,
                    category = "subtitles",
                    status = "open",
                    reportCount = 3,
                    reporterName = "Bob",
                    summaryText = "Sync off by 2s",
                    userId = "u-2",
                    timestampMs = 8L,
                ).detailsFor(target)
                .let {
                    it shouldContainKey "episodeTitle"
                    it shouldContainKey "year"
                    it shouldContainKey "seasonNumber"
                    it shouldContainKey "episodeNumber"
                    it shouldContainKey "summaryText"
                }
        }
    })
