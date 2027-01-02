# Webhooks

Miru can send events to HTTP endpoints, for example to post in a chat when a stream starts transcoding, or to run an automation when the media server goes down.

What is described here is part of the [compatibility promise](compatibility.md): ignore fields and events you do not know.

- [Setting up a target](#setting-up-a-target)
- [Receiving events](#receiving-events)
- [Events](#events)
- [Payload](#payload)
- [Troubleshooting](#troubleshooting)

## Setting up a target

Admins add targets on the Admin page under **Outbound Webhooks & Delivery Log**, or with `/api/v1/admin/webhooks`. **Send Test** sends a `webhook.test` event right away and shows the result.

| Setting | API field | Default | Allowed |
| --- | --- | --- | --- |
| Name | `name` | | 1 to 100 characters |
| URL | `url` | | `http` or `https`, up to 2,048 characters, without a username or password |
| Events | `subscribedEvents` | | At least one of the [events](#events) |
| Enabled | `enabled` | `true` | |
| Cooldown, in seconds | `cooldownSeconds` | `60` | 0 to 86,400 |
| Concurrent streams | `concurrentStreamThreshold` | `3` | 2 to 50 |
| Buffering count | `bufferingSpikeThreshold` | `3` | 2 to 20 |
| Buffering window, in seconds | `bufferingWindowSeconds` | `120` | 10 to 3,600 |
| Transcodes of 4K only | `transcode4kOnly` | `false` | |
| Software transcodes only | `transcodeSwOnly` | `false` | |
| Bandwidth threshold, in Mbps | `bandwidthThresholdMbps` | `50` | 1 to 10,000 |
| WAN bandwidth only | `bandwidthWanOnly` | `true` | |
| Servers | `serverScope`, `serverIds` | `ALL`, `[]` | `ALL` (with empty `serverIds`) or `SELECTED` with one or more existing server IDs |
| Signing secret | `signingSecret` | | Up to 512 characters |
| Authorization header | `authHeaderName`, `authHeaderValue` | | Name up to 128 characters, value up to 2,048 |

- Storing a signing secret or an authorization header needs `MIRU_ENCRYPTION_KEY`. Both are encrypted, and neither is ever returned by the API.
- Query parameters of the URL are hidden once it is saved.
- The URL may point to the local network. Cloud metadata services and link-local, multicast and unspecified addresses are refused.
- The authorization header cannot replace the headers Miru sets itself.
- A target with `serverScope: ALL` receives events from every media server, including servers connected later. A target with `serverScope: SELECTED` receives events only from the listed `serverIds` (and stops firing if all of its scoped servers are removed, rather than widening to all servers). **Send Test** uses the first scoped server for `SELECTED` targets when available.

A target does not get the same event again within its cooldown: for the same stream, for the same user with `stream.concurrent_limit`, for the same server with the `server.*` events, and for the same user and item on a server with `playback.watched`.

## Receiving events

Each delivery is a `POST` with a JSON body and these headers:

| Header | Value |
| --- | --- |
| `Content-Type` | `application/json; charset=utf-8` |
| `User-Agent` | `Miru/<version>` |
| `X-Miru-Event` | The event, the same as `event` in the body. |
| `X-Miru-Delivery` | ID of the delivery, as in the delivery log. Retries of a delivery keep it, so it can be used to spot repeats. |
| `X-Miru-Signature-256` | The signature, if the target has a signing secret. |

Answer with any `2xx` status, and do slow work afterwards.

### Verifying the signature

`X-Miru-Signature-256` is `sha256=` followed by the HMAC-SHA256 of the raw request body, keyed with the signing secret, in lowercase hexadecimal:

```
X-Miru-Signature-256: sha256=f4a3c7502660171ad2170df1a0360d8da6e579a10084c4f49a8845531d04fe64
```

This is the signature of the body `{"event":"webhook.test"}` with the secret `secret`, to try an implementation with.

The prefix names the algorithm and is part of the value, as in GitHub's `X-Hub-Signature-256`. Include it when comparing, or remove it first. Use the body as it was received, before parsing it, and compare in constant time.

Python:

```python
import hashlib, hmac

def is_from_miru(secret: str, body: bytes, header: str) -> bool:
    expected = "sha256=" + hmac.new(secret.encode(), body, hashlib.sha256).hexdigest()
    return hmac.compare_digest(expected, header)
```

Node.js:

```js
import { createHmac, timingSafeEqual } from 'node:crypto';

function isFromMiru(secret, body, header) {
  const expected = Buffer.from('sha256=' + createHmac('sha256', secret).update(body).digest('hex'));
  const actual = Buffer.from(header ?? '');
  return expected.length === actual.length && timingSafeEqual(expected, actual);
}
```

Shell, to check a saved body:

```sh
openssl dgst -sha256 -hmac "$SECRET" -r body.json | cut -d' ' -f1
```

### Retries

| Result | What happens |
| --- | --- |
| `2xx` | Delivered |
| Network error, timeout, `408`, `429`, `5xx` | Tried twice more, after 2 and then 6 seconds |
| Any other status | Failed at once. Redirects are not followed |

The timeout is 5 seconds to connect and 10 seconds in total. Test deliveries are not retried.

Up to four deliveries are sent at a time, including the ones that wait for a retry, and up to 128 more wait in memory. Events are dropped when that is full, waiting ones are lost on a restart, and the order is not guaranteed.

## Events

| Event | Sent when | `details` |
| --- | --- | --- |
| `transcode.started` | A stream starts transcoding video (optionally filtered to 4K and/or software transcodes). | `hwTranscode`, `is4k`, `videoResolution`, `videoCodec`, `transcodeVideoCodec` |
| `stream.decision_changed` | A live stream changes decision (e.g. Direct Play to Transcode, or audio-only transcode). | `previousStreamDecision`, `streamDecision`, `videoDecision`, `audioDecision`, `hwTranscode`, `videoResolution`, `videoCodec`, `transcodeVideoCodec`, `audioCodec`, `transcodeAudioCodec` |
| `stream.concurrent_limit` | A user has more streams than the target's threshold. | `activeStreamCount`, `threshold` |
| `stream.buffering_spike` | A stream started buffering as often as the target's threshold within its window. | `bufferingCount`, `threshold`, `windowSeconds` |
| `bandwidth.threshold` | Aggregate server bandwidth (WAN or total) exceeds the target's Mbps threshold. | `bandwidthKbps`, `bandwidthMbps`, `thresholdMbps`, `wanOnly`, `streamCount` |
| `stream.terminated` | Miru stopped a stream, for an admin or a guardrail. | `reason`, `source`, `actorName`, `ruleType` |
| `stream.terminate_failed` | An admin or guardrail termination failed against the upstream media server. | `reason`, `source`, `actorName`, `ruleType`, `errorMessage` |
| `guardrail.warned` | A guardrail rule in `WARN` (dry-run) mode matched an active stream. | `ruleType`, `reason`, `actorName` |
| `server.unreachable` | Three checks of the media server in a row failed. | `consecutiveFailures`, `reason` |
| `server.recovered` | The media server answers again after `server.unreachable`. | `outageDurationSec` |
| `server.realtime_degraded` | A media server's WebSocket dropped and stayed in polling fallback past the threshold. | `state`, `degradedAfterSec`, `reconnectAttempts` |
| `server.realtime_restored` | A media server's WebSocket reconnected after `server.realtime_degraded`. | `degradedDurationSec` |
| `playback.started` | A playback session starts on a media server. | `ratingKey`, `parentTitle`, `parentIndex`, `mediaIndex`, `year`, `librarySectionKey`, `durationMs`, `viewOffsetMs`, `location`, `playerMachineId` |
| `playback.stopped` | A playback session stops (every stop, regardless of watched status). | `historyId`, `ratingKey`, `parentTitle`, `parentIndex`, `mediaIndex`, `year`, `librarySectionKey`, `durationMs`, `viewOffsetMs`, `watchedDurationSec`, `pausedDurationSec`, `completionPercent`, `watched`, `stopReason` |
| `playback.paused` | A playback session transitions into `paused`. | `ratingKey`, `previousState`, `viewOffsetMs`, `durationMs`, `pausedDurationSec` |
| `playback.resumed` | A paused playback session returns to `playing`. | `ratingKey`, `previousState`, `viewOffsetMs`, `durationMs`, `pausedDurationSec` |
| `playback.watched` | A play finishes and becomes watched (`isWatched = true`) in history for the first time. | `historyId`, `ratingKey`, `parentTitle`, `parentIndex`, `mediaIndex`, `year`, `librarySectionKey`, `durationMs`, `viewOffsetMs`, `watchedDurationSec`, `pausedDurationSec`, `completionPercent`, `watchedThresholdPercent`, `startedAtMs`, `stoppedAtMs`, `stopReason` |
| `library.item_added` | New media items are detected after a debounced library scan (grouped per show/artist). | `sectionKey`, `sectionTitle`, `mediaType`, `ratingKey`, `title`, `grandparentTitle`, `parentTitle`, `year`, `videoResolution`, `addedCount`, `itemTitles` |
| `library.sync_completed` | A fast or deep library sync completes on a media server. | `mode`, `syncedSections`, `totalItemsSynced`, `snapshotsCreated`, `prunedItems` |
| `library.sync_failed` | A library sync fails for one or more sections on a media server. | `mode`, `syncedSections`, `failedSections`, `reason` |
| `library.stale_media_detected` | Scheduled library hygiene scan finds stale or unwatched media in a library section (digest per section, disabled by default in **Admin → Tasks**). | `sectionKey`, `sectionTitle`, `sectionType`, `unwatchedDays`, `totalStaleCount`, `totalReclaimableBytes`, `neverPlayedCount`, `truncated`, `items` |
| `user.new_device` | A user streams from a client/device machine ID not previously seen in history. | `playerMachineId`, `playerName`, `playerPlatform`, `playerProduct`, `location` |
| `user.added` | User sync discovers a new user added to a media server roster. | `externalUserId`, `username`, `isAdmin` |
| `user.access_revoked` | User sync deactivates a user who no longer has access to a media server. | `externalUserId`, `username` |
| `auth.unlinked_user_login` | A non-admin OIDC/SSO user signs in with no linked media-server profile. | `accountId`, `username`, `authProvider`, `email`, `emailVerified` |
| `auth.rate_limited` | Login or setup requests hit Miru's auth rate limiter. | `endpoint`, `limitType`, `clientIp`, `username`, `retryAfterSeconds` |
| `import.completed` | An async Tautulli, Tracearr, or native media server history import job finishes. | `source`, `jobId`, `dryRun`, `usersUpserted`, `historyImported`, `historySkippedDuplicate`, `malformedRows`, `durationMs` |
| `import.failed` | An async Tautulli, Tracearr, or native media server history import job fails. | `source`, `jobId`, `dryRun`, `reason`, `durationMs` |
| `backup.completed` | A manual or scheduled SQLite database backup finishes and passes integrity verification. | `backupId`, `filename`, `trigger`, `compressedSizeBytes`, `uncompressedSizeBytes`, `sha256`, `schemaVersion`, `durationMs`, `verified`, `prunedCount`, `storageLocations`, `s3Key`, `encrypted`, `s3PrunedCount` |
| `backup.failed` | A manual or scheduled SQLite database backup fails. | `trigger`, `error`, `durationMs` |
| `media_request.created` | A new media request is detected during Silo or Seerr request sync (once per deduplicated logical request). | `requestId`, `externalRequestId`, `sourceType`, `sourceDisplayName`, `mediaType`, `title`, `year`, `is4k`, `seasons`, `requestStatus`, `needsApproval`, `requesterName` |
| `media_request.failed` | A non-baseline media request transitions to `failed` (or arrives newly failed) during Silo or Seerr request sync (once per deduplicated logical request). | `requestId`, `externalRequestId`, `sourceType`, `sourceDisplayName`, `mediaType`, `title`, `year`, `is4k`, `seasons`, `requestStatus`, `requesterName`, `outcomeReason` |
| `media_request.available` | A non-baseline media request transitions to `completed` or media availability `available` (or arrives newly available) during Silo or Seerr request sync (once per deduplicated logical request, excluding `declined`, `cancelled`, and `failed`). | `requestId`, `externalRequestId`, `sourceType`, `sourceDisplayName`, `mediaType`, `title`, `year`, `is4k`, `seasons`, `requestStatus`, `requesterName` |
| `media.issue_reported` | A new `open` reported media issue is detected during Silo or Seerr issues sync (once per deduplicated logical issue). | `issueId`, `externalIssueId`, `sourceType`, `sourceDisplayName`, `mediaType`, `title`, `episodeTitle`, `year`, `seasonNumber`, `episodeNumber`, `category`, `status`, `reportCount`, `reporterName`, `summaryText` |
| `webhook.test` | An admin sends a test. It cannot be subscribed to. | `message` |

### Fields of `details`

| Field | Type | Description |
| --- | --- | --- |
| `hwTranscode` | boolean | Whether the transcode is hardware-accelerated. |
| `is4k` | boolean | Whether the source is 4K or higher. |
| `videoResolution` | string | Resolution of the source, if known. |
| `videoCodec` | string | Codec of the source, if known. |
| `transcodeVideoCodec` | string | Codec it is transcoded to, if known. |
| `audioCodec` | string | Audio codec of the source, if known. |
| `transcodeAudioCodec` | string | Audio codec it is transcoded to, if known. |
| `previousStreamDecision` | string | Stream decision before the change. |
| `activeStreamCount` | integer | Streams the user has now. |
| `threshold` | integer | The target's threshold for this event. |
| `bufferingCount` | integer | How often the stream started buffering within the window. |
| `windowSeconds` | integer | The target's window. |
| `bandwidthMbps` | number | Aggregate active bandwidth in Mbps (rounded to 2 decimals). |
| `thresholdMbps` | integer | The target's configured bandwidth threshold in Mbps. |
| `wanOnly` | boolean | Whether the threshold measures WAN streams only (`true`) or all streams (`false`). |
| `streamCount` | integer | Active streams included in the bandwidth measurement. |
| `reason` | string | Message shown to the viewer, or why a check, sync, or import failed. |
| `source` | string | `MANUAL` or `GUARDRAIL` for stream terminations; `tautulli`, `tracearr`, or `<serverType>-native` (e.g. `plex-native`, `silo-native`, `jellyfin-native`) for imports. |
| `actorName` | string | Username of the admin, or the name of the guardrail. |
| `ruleType` | string | `TRANSCODE_4K`, `PAUSED_TIMEOUT` or `CONCURRENT_STREAMS`. Only for guardrails. |
| `errorMessage` | string | Sanitized error message returned when stream termination failed. |
| `consecutiveFailures` | integer | Failed checks so far. |
| `outageDurationSec` | integer | How long the server was unreachable, in seconds. |
| `degradedAfterSec` | integer | How long realtime stayed disconnected before alerting, in seconds. |
| `reconnectAttempts` | integer | Reconnect attempts made while degraded. |
| `degradedDurationSec` | integer | Total duration realtime was degraded before reconnecting, in seconds. |
| `historyId` | string | ID of the recorded playback history entry in Miru, if persisted. |
| `ratingKey` | string | Media server item key. |
| `parentTitle` | string | Season or album title, if known. |
| `parentIndex` | integer | Season or disc number, if known. |
| `mediaIndex` | integer | Episode or track number, if known. |
| `year` | integer | Release year, if known. |
| `librarySectionKey` | string | Library section key on the media server, if known. |
| `durationMs` | integer | Total item runtime or import job duration, in milliseconds. |
| `viewOffsetMs` | integer | Playback position, in milliseconds. |
| `watchedDurationSec` | integer | Active watched duration excluding pauses, in seconds. |
| `pausedDurationSec` | integer | Accumulated paused duration, in seconds. |
| `completionPercent` | number | Completion percentage reached (`0` to `100`). |
| `watched` | boolean | Whether the stopped play met the watched threshold. |
| `watchedThresholdPercent` | integer | Miru's configured `WATCHED_THRESHOLD_PERCENT` threshold. |
| `startedAtMs` | integer | Playback start timestamp, in Unix epoch milliseconds. |
| `stoppedAtMs` | integer | Playback stop timestamp, in Unix epoch milliseconds. |
| `stopReason` | string | `EXPLICIT_STOP`, `VANISHED` or `CRASH_RECOVERY`. |
| `previousState` | string | Playback state prior to pausing or resuming. |
| `location` | string | Network location of the stream (`lan` or `wan`). |
| `playerMachineId` | string | Client/device machine identifier reported by the media server. |
| `playerProduct` | string | Client application/product reported by the player, if known. |
| `sectionKey` | string | Key of the library section. |
| `sectionTitle` | string | Title of the library section. |
| `sectionType` | string | Media type of the library section (`movie`, `show`, `artist`, etc.). |
| `unwatchedDays` | integer | The target's configured stale-media unwatched threshold in days. |
| `totalStaleCount` | integer | Total stale items matching the threshold in the library section. |
| `totalReclaimableBytes` | integer | Combined file size in bytes of all stale items in the section. |
| `neverPlayedCount` | integer | Number of stale items in the section with zero recorded plays. |
| `truncated` | boolean | Whether `items` was capped at the 50-item digest limit (`totalStaleCount > items.length`). |
| `items` | array | Up to 50 heaviest stale items sorted by `fileSizeBytes` descending; each entry includes `ratingKey`, `mediaType`, `title`, `addedAtMs`, `daysSinceAdded`, `playCount`, plus optional `grandparentTitle`, `year`, `fileSizeBytes`, `videoResolution`, `lastPlayedAtMs`, and `daysSinceLastPlayed`. |
| `addedCount` | integer | Number of newly added items in the grouped batch. |
| `itemTitles` | array | Up to 25 titles of the newly added items in the batch. |
| `mode` | string | Library sync mode (`FAST` or `DEEP`). |
| `syncedSections` | integer | Number of library sections synced successfully. |
| `failedSections` | integer | Number of library sections that failed to sync. |
| `totalItemsSynced` | integer | Total library items scanned during the sync. |
| `snapshotsCreated` | integer | Number of library growth snapshots recorded. |
| `prunedItems` | integer | Number of removed items pruned from the local cache. |
| `externalUserId` | string | User ID on the upstream media server. |
| `isAdmin` | boolean | Whether the media server user has admin privileges. |
| `accountId` | string | Miru auth account ID. |
| `authProvider` | string | Authentication provider (`OIDC`). |
| `email` | string | Email address on the account, if known. |
| `emailVerified` | boolean | Whether the IdP reported the email as verified, if known. |
| `endpoint` | string | Rate-limited auth endpoint (`login` or `setup`). |
| `limitType` | string | Rate-limit bucket tripped (`ip` or `account`). |
| `clientIp` | string | Client IP address that triggered rate limiting. |
| `retryAfterSeconds` | integer | Seconds the client must wait before retrying. |
| `source` | string | Import source identifier (`tautulli`, `tracearr`, or `server`). |
| `jobId` | string | Async import job ID (Tautulli, Tracearr, or native media server). |
| `dryRun` | boolean | Whether the import job ran in dry-run preview mode. |
| `usersUpserted` | integer | Number of users discovered/upserted during the import. |
| `historyImported` | integer | Number of new playback history rows imported. |
| `historySkippedDuplicate` | integer | Number of duplicate history rows skipped. |
| `malformedRows` | integer | Number of malformed source rows skipped. |
| `backupId` | string | Unique identifier of the created backup archive (without `.db.gz`). |
| `filename` | string | Filename of the compressed backup archive (e.g. `miru-backup-...db.gz`). |
| `trigger` | string | How the backup was triggered (`manual` or `scheduled`). |
| `compressedSizeBytes` | integer | Size of the gzip-compressed backup archive in bytes. |
| `uncompressedSizeBytes` | integer | Size of the verified SQLite database snapshot before compression, in bytes. |
| `sha256` | string | Hex-encoded SHA-256 checksum of the compressed backup archive. |
| `schemaVersion` | string | Latest applied Flyway schema version inside the backup, if known. |
| `verified` | boolean | Whether `PRAGMA quick_check` succeeded on the snapshot before compression. |
| `prunedCount` | integer | Number of older scheduled backups deleted by retention pruning during the run. |
| `storageLocations` | array | Storage locations where the completed backup resides (e.g. `["local"]`, `["local", "s3"]`, or `["s3"]`). |
| `s3Key` | string | Full S3 object key when uploaded to an off-site S3 target. |
| `encrypted` | boolean | Whether the off-site S3 archive was encrypted client-side (`MIRUENC1`, `.db.gz.enc`). |
| `s3PrunedCount` | integer | Number of older scheduled backups deleted from S3 by retention pruning during the run. |
| `error` | string | Sanitized error message explaining why the backup failed. |
| `requestId` | string | Miru's internal ID for the deduplicated logical media request. |
| `externalRequestId` | string | Upstream request ID on the primary request source. |
| `sourceType` | string | Primary request source identifier (`silo` or `seerr`). |
| `sourceDisplayName` | string | Configured display name of the primary request source. |
| `seasons` | array | Requested TV season numbers, when applicable. |
| `requestStatus` | string | Canonical request status (e.g. `pending`, `approved`, `queued`, `downloading`, `completed`, `failed`). |
| `needsApproval` | boolean | Whether the request is currently awaiting admin approval (`requestStatus == "pending"`). |
| `requesterName` | string | Resolved display name of the requester. |
| `outcomeReason` | string | Optional upstream reason explaining why a media request failed. |
| `issueId` | string | Miru's internal ID for the deduplicated logical reported issue. |
| `externalIssueId` | string | Upstream issue ID on the primary issue source. |
| `episodeTitle` | string | Title of the affected episode, when applicable. |
| `seasonNumber` | integer | Season number of the affected show, season, or episode, when applicable. |
| `episodeNumber` | integer | Episode number of the affected episode, when applicable. |
| `category` | string | Canonical issue category (`video`, `audio`, `subtitles`, `metadata`, `version`, or `other`). |
| `status` | string | Canonical issue status (`open`, `resolved`, or `dismissed`). |
| `reportCount` | integer | Total user reports attached to the deduplicated issue. |
| `reporterName` | string | Resolved display name of the reporter. |
| `summaryText` | string | Optional summary or initial report description snippet. |
| `message` | string | Text of the test. |

## Payload

| Field | Type | Description |
| --- | --- | --- |
| `schemaVersion` | integer | `1`. It only changes with a major release. |
| `event` | string | One of the events above. |
| `eventId` | string | ID of the event for this target. |
| `timestamp` | string | When it happened, in UTC (ISO 8601). |
| `server` | object | The media server, if known. |
| `user` | object | The user, for events about a stream, if known. |
| `session` | object | The stream, for events about one. |
| `details` | object | What is specific to the event. Always there, possibly empty. |

Fields without a value are left out rather than sent as `null`.

### Fields of `server` and `user`

| Field | Type | Description |
| --- | --- | --- |
| `id` | string | ID in Miru. |
| `name` | string | Name of the server, if known. |
| `externalUrl` | string | Browser-reachable URL configured for the server, if set. |
| `username` | string | Username. |
| `displayName` | string | The person's name: the one set in Miru, else their name from the media server, if there is one. |

### Fields of `session`

| Field | Type | Description |
| --- | --- | --- |
| `sessionKey` | string | Key of the stream. Always there. |
| `sessionId` | string | ID of the Plex session. |
| `state` | string | `playing`, `paused`, `buffering` or `stopped` (for `playback.watched`). Always there. |
| `mediaType` | string | `movie`, `episode`, `track`, `clip`, `live_tv` or another type. Always there. |
| `title` | string | Title of the movie, episode or track. Always there. |
| `parentTitle` | string | Season or album title. |
| `grandparentTitle` | string | Title of the show, or name of the artist. |
| `streamDecision` | string | `direct_play`, `direct_stream` or `transcode`. Always there. |
| `videoDecision` | string | The same for the video alone. |
| `audioDecision` | string | The same for the audio alone. |
| `videoResolution` | string | Resolution of the source. |
| `videoCodec` | string | Codec of the source. |
| `transcodeVideoCodec` | string | Codec it is transcoded to. |
| `audioCodec` | string | Audio codec of the source. |
| `transcodeAudioCodec` | string | Audio codec it is transcoded to. |
| `hwTranscode` | boolean | Whether hardware transcoding is used. Always there. |
| `playerName` | string | Name of the player. |
| `playerPlatform` | string | Platform of the player. |
| `bandwidthKbps` | integer | Bandwidth of the stream. |

### Examples

A stream stopped by a guardrail:

```json
{
  "schemaVersion": 1,
  "event": "stream.terminated",
  "eventId": "5c0b0e62-1a52-4c52-9a30-5f0f6b7d7f0e",
  "timestamp": "2026-11-25T18:04:05Z",
  "server": { "id": "srv-1", "name": "Plex", "externalUrl": "https://plex.example.com" },
  "user": { "id": "u-1", "username": "alice", "displayName": "Alice" },
  "session": {
    "sessionKey": "42",
    "sessionId": "x8f3k2",
    "state": "playing",
    "mediaType": "episode",
    "title": "Half Loop",
    "parentTitle": "Season 1",
    "grandparentTitle": "Severance",
    "streamDecision": "transcode",
    "videoDecision": "transcode",
    "audioDecision": "direct_stream",
    "videoResolution": "4k",
    "videoCodec": "hevc",
    "transcodeVideoCodec": "h264",
    "audioCodec": "eac3",
    "transcodeAudioCodec": "aac",
    "hwTranscode": true,
    "playerName": "Living Room",
    "playerPlatform": "tvOS",
    "bandwidthKbps": 18000
  },
  "details": {
    "reason": "4K video transcoding is disabled on this server.",
    "source": "GUARDRAIL",
    "actorName": "Guardrail: 4K Transcode",
    "ruleType": "TRANSCODE_4K"
  }
}
```

The media server is back after five minutes:

```json
{
  "schemaVersion": 1,
  "event": "server.recovered",
  "eventId": "0d6a5b1e-7f0c-4b0b-8f53-3b1f5d1c9a77",
  "timestamp": "2026-11-25T18:09:05Z",
  "server": { "id": "srv-1", "name": "Plex", "externalUrl": "https://plex.example.com" },
  "details": { "outageDurationSec": 300 }
}
```

A viewer finishes watching an episode:

```json
{
  "schemaVersion": 1,
  "event": "playback.watched",
  "eventId": "9c2e34d1-6f3c-4d2f-b1f8-3d8a7e0b4c11",
  "timestamp": "2026-11-25T19:02:00Z",
  "server": { "id": "srv-1", "name": "Plex", "externalUrl": "https://plex.example.com" },
  "user": { "id": "u-1", "username": "alice", "displayName": "Alice" },
  "session": {
    "sessionKey": "42",
    "sessionId": "x8f3k2",
    "state": "stopped",
    "mediaType": "episode",
    "title": "Half Loop",
    "parentTitle": "Season 1",
    "grandparentTitle": "Severance",
    "streamDecision": "transcode",
    "videoDecision": "transcode",
    "audioDecision": "direct_stream",
    "videoResolution": "4k",
    "videoCodec": "hevc",
    "transcodeVideoCodec": "h264",
    "audioCodec": "eac3",
    "transcodeAudioCodec": "aac",
    "hwTranscode": true,
    "playerName": "Living Room",
    "playerPlatform": "tvOS",
    "bandwidthKbps": 18000
  },
  "details": {
    "historyId": "hist-1",
    "ratingKey": "rk-1",
    "parentTitle": "Season 1",
    "parentIndex": 1,
    "mediaIndex": 2,
    "year": 2022,
    "librarySectionKey": "2",
    "durationMs": 3000000,
    "viewOffsetMs": 2775000,
    "watchedDurationSec": 2760,
    "pausedDurationSec": 45,
    "completionPercent": 92.5,
    "watchedThresholdPercent": 85,
    "startedAtMs": 1764094515000,
    "stoppedAtMs": 1764097320000,
    "stopReason": "EXPLICIT_STOP"
  }
}
```

## Troubleshooting

The delivery log on the Admin page, and `GET /api/v1/admin/webhooks/deliveries`, keep the last 1,000 deliveries with their status (`DELIVERED`, `RETRYING` or `FAILED`), attempts, HTTP status and error.

| Problem | Likely cause |
| --- | --- |
| Nothing in the log | The target is disabled or not subscribed to the event, the threshold was not reached, or the event fell within the cooldown. |
| The signature does not match | The body was parsed and written again before checking, the `sha256=` prefix was left out on one side, or the secret differs. |
| No `X-Miru-Signature-256` header | The target has no signing secret. |
| `redirects are disabled` | The URL answers with a redirect. Use the one it points to. |
| `host is blocked for SSRF protection`, or a blocked IP range | The URL points to a refused address. |
| A secret or header cannot be saved | `MIRU_ENCRYPTION_KEY` is not set, or is shorter than 32 characters. |
| Deliveries fail after the key changed | Stored secrets can only be read with the key they were saved with. Enter them again. |

---

## Inbound Webhooks (Push Nudges into Miru)

Miru also exposes a provider-agnostic inbound webhook receiver at `POST /api/v1/webhooks/inbound/{endpointId}` (ADR-006) so upstream services such as **Seerr**, **Silo**, and the optional **Miru Companion Plugin (`silo-plugin-miru`)** can trigger near-real-time targeted syncs (`media_requests`, `reported_issues`, `library_catalog`, `live_sessions`) without waiting for scheduled poll intervals.

### Authentication Modes & HMAC Schemes

- **Bearer Token (`bearer_token`):** `Authorization: Bearer <secret>` (one-way SHA-256 hash; does not require `MIRU_ENCRYPTION_KEY`).
- **Custom Header (`header_token`):** `<custom-header>: <secret>` (one-way SHA-256 hash; does not require `MIRU_ENCRYPTION_KEY`).
- **HMAC-SHA256 (`hmac_sha256`, requires `MIRU_ENCRYPTION_KEY >= 32` chars):**
  - **`miru_v1` (default — used by `silo-plugin-miru` and custom scripts):** `X-Miru-Timestamp: <unixSeconds>` + `X-Miru-Signature-256: sha256=<64-hex>` over `"<unixSeconds>." + rawBodyBytes` (`±300 s` replay window).
  - **`silo_v1` (Silo built-in Server Notification Channels — not compatible with `silo-plugin-miru`):** `X-Silo-Signature: t=<unixSeconds>,v1=<64-hex>` (with optional `X-Silo-Timestamp` match check) over `"<unixSeconds>." + rawBodyBytes` (`±300 s` replay window).

### Silo Setup: Instant Sync Webhook vs. Miru Companion Plugin

Silo integrates with Miru through two complementary push channels under **Admin → Integrations → Silo**:

| Channel | What it delivers | URL / Private network rules | Auth format |
| :--- | :--- | :--- | :--- |
| **Instant Sync Webhook** (Silo built-in Server Notification Channel) | Instant **media request** updates (plus optional catalog nudges) | Strictly **`https://` only** (plain `http://` is rejected). For private/LAN Miru IPs, enable **Allow webhooks to private addresses** in Silo under **Settings → Notifications** (`/admin/settings/notifications`) → **Personal webhooks → Advanced**. | `hmac_sha256` (`silo_v1`) |
| **Miru Companion Plugin** ([`silo-plugin-miru`](https://github.com/hononeko/silo-plugin-miru), `hononeko.miru`) | Instant **reported issues**, bidirectional **Resolve / Dismiss / Reopen**, admin **replies & internal notes**, plus real-time **catalog & live-session** wakeups | Supports both **`http://`** (LAN, Docker, Kubernetes DNS) and **`https://`** when **Allow private/LAN Miru URLs** is enabled. | `hmac_sha256` (`miru_v1`) or `bearer_token` |

#### 1. Silo Instant Sync Webhook (One-Click Auto-Configuration)

For Silo servers connected with an unscoped admin API key (and `MIRU_ENCRYPTION_KEY >= 32` chars configured), you can set up the webhook directly at the end of the **Add Server** flow or anytime under **Admin → Integrations → Silo** (**Instant Sync Webhook**):

1. If Miru resolves to a private/LAN/RFC 1918 IP, open Silo **Settings → Notifications** (`/admin/settings/notifications`) → **Personal webhooks → Advanced** and enable **Allow webhooks to private addresses** (this setting governs Server Notification Channels too).
2. Enter or confirm the **Miru Webhook Base URL** (Silo strictly requires `https://`).
3. Optionally open **Advanced options** and enable **Also trigger library catalog sync** (off by default since Silo already streams live catalog events over WebSocket).
4. Click **Auto-configure in Silo**. Miru creates a signed `type = "generic"` Server Notification Channel via `POST /api/v2/admin/notifications/server-channels`, stores Silo's generated signing secret encrypted at rest, and triggers a synchronous test ping (`"test": true` → `200 OK`, zero sync).

From the same card you can send live tests, reconfigure the base URL/topics in place (`PUT`), atomically rotate the signing secret on both Silo and Miru, or remove the channel from both sides. Manual pairing (for scoped `admin:monitor:read` keys or custom scripts) remains available under **Admin → Webhooks → Inbound** using the `silo` classifier and `silo_v1` HMAC format.

#### 2. Silo Miru Companion Plugin (`silo-plugin-miru`)

1. **Install the plugin in Silo:** Open **Settings → Plugins → Repositories** (`/admin/settings/plugins`), add the custom repository URL:
   ```text
   https://raw.githubusercontent.com/hononeko/silo-plugin-miru/catalog/manifest.json
   ```
   Then install and enable **Miru Companion** (`hononeko.miru`) from the Catalog.
2. **One-click pairing (recommended with an unscoped Silo admin key):** In **Miru → Admin → Integrations → Silo → Miru Companion Plugin**, click **Recheck**, confirm your Miru Base URL (`http://` LAN/Docker/Kubernetes or `https://`), and click **Pair companion plugin**. Miru creates a `miru_v1` inbound endpoint (or `bearer_token` if `MIRU_ENCRYPTION_KEY` is unset), registers Miru as Silo's active issue tracker (**Send issues to → Miru**), configures optional Event Push, and verifies connectivity.
3. **Manual pairing (for scoped keys):** Click **Manual setup** on the **Miru Companion Plugin** section (which pre-selects `classifier: silo`, `hmac_sha256` with `miru_v1`, and `reported_issues` / `library_catalog` / `live_sessions`), create the endpoint, and copy the **Endpoint ID** and **Webhook Secret**. In Silo **Settings → Issues** (`/admin/settings/issues`):
   - Click **+ Add tracker → Miru**, enter your Miru Base URL, paste Miru's **Webhook Secret** into Silo's **API key** field (not a Miru admin API key), paste the **Endpoint ID** into **Miru Inbound Endpoint ID**, match **Authentication mode** (`miru_v1` or `bearer_token` — never `silo_v1`), enable **Share comments with the tracker** and **Show the tracker's messages to reporters**, and save.
   - Under **General → Send issues to**, switch from `Silo only` to your Miru tracker.

> **Pre-existing issues:** Silo only attaches issues to the active tracker when they are created. Issues reported while Silo was set to `Silo only` remain view-only in Miru; newly reported issues become interactive immediately.

### Seerr Instant Sync Webhook (One-Click Auto-Configuration & Manual Setup)

When **`ENABLE_SEERR_INTEGRATION=true`**, Miru includes a built-in **`seerr`** payload classifier and one-click auto-configuration for Seerr / Overseerr / Jellyseerr's global Webhook notification agent (`/api/v1/settings/notifications/webhook{,/test}`). Subscribed topics and Seerr notification flags automatically intersect with `ENABLE_MEDIA_REQUESTS` and `ENABLE_REPORTED_ISSUES`:

- **How classification works:** `TEST_NOTIFICATION` (and `"Test Notification"` test pings) return `200 OK` with zero sync triggered. Request events (`MEDIA_PENDING`, `MEDIA_APPROVED`, `MEDIA_AUTO_APPROVED`, `MEDIA_AVAILABLE`, `MEDIA_DECLINED`, `MEDIA_FAILED`, `MEDIA_AUTO_REQUESTED`) trigger `media_requests` sync; issue events (`ISSUE_CREATED`, `ISSUE_COMMENT`, `ISSUE_RESOLVED`, `ISSUE_REOPENED`) trigger `reported_issues` sync; customized or unrecognized payloads fall back to the endpoint's `allowedTopics`.
- **Works without `MIRU_ENCRYPTION_KEY`:** Authenticates with `Authorization: Bearer <secret>` (hashed at rest in Miru via SHA-256), supporting both UI-managed and env-managed (`SEERR_URL`/`SEERR_API_KEY`) Seerr deployments, over either **`http://`** (LAN, Docker, or Kubernetes) or **`https://`**.
- **One-click setup:** Under **Admin → Integrations → Seerr → Instant Sync Webhook** (or `POST /api/v1/admin/integrations/seerr/inbound-webhook/auto-configure`), enter the Miru URL Seerr can reach and click **Auto-configure in Seerr**. Because Seerr has only one global Webhook agent, Miru inspects Seerr first and requires explicit confirmation (`overwriteExisting: true`) before replacing an already-active non-Miru webhook. Removing the webhook from Miru disables Seerr's webhook agent *only* if it still points to Miru.
- **Manual setup:** Open **Admin → Webhooks → Inbound** (or click **Manual setup in Webhooks** on the Seerr card), select classifier **`Seerr`** and **`Bearer Token`** auth, then paste the Receiver URL, `Bearer <secret>` into Seerr's **Authorization Header**, and either Seerr's default JSON payload or Miru's minimal template:
  ```text
  {"notification_type":"{{notification_type}}","event":"{{event}}","subject":"{{subject}}"}
  ```
