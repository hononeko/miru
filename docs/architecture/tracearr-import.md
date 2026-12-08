# Design Document: Tracearr Historical Data Import (Phase 1)

> **Status:** Scoped for Implementation (Phase 1 — Tracearr Public API v2)  
> **Target Systems:** Miru Backend (Kotlin/Ktor + Arrow-kt, SQLite & PostgreSQL), CLI (`miru import tracearr`), Web PWA (`web/`), OpenAPI v1  
> **Reference Source:** `connorgallopo/Tracearr` (Public API v2, Drizzle schema, TimescaleDB setup, backup service)

---

## 1. Scope, Goals & Non-Goals

### Goals (Phase 1)
1. **Zero-friction Web UI & CLI migration from a live Tracearr instance** via **Tracearr Public API v2** (`/api/v2/public/*`), supporting all **Plex** and **Jellyfin** servers tracked in Tracearr (including `historical` disconnected servers).
2. **Multi-server Inspect → Map → Run workflow** — discover Tracearr servers, map each selected Plex/Jellyfin server onto an existing matching-type Miru server or an optional offline placeholder server, preview via dry-run, and execute with live progress, cooperative cancellation, and safe idempotent re-runs.
3. **Supported media types only (`movie`, `episode`, `track`)** — deterministically skip unsupported Tracearr media types (`live`, `photo`, `trailer`, `unknown`, etc.) and active/unclosed sessions without flagging them as malformed rows.
4. **Accurate identity reconciliation** — map Tracearr's per-server accounts (`accounts[].external_user_id`) and reconcile Tracearr's Plex local-owner ID (`"1"`) against Miru's Plex.tv-keyed owner accounts so re-imports never mint duplicate users.
5. **High stream telemetry fidelity** — populate Miru's `StreamTechRecord` and `TranscodeCauseClassifier` from Tracearr's scalar codec/resolution columns and JSONB blocks (`source_video_details`, `stream_video_details`, `stream_audio_details`, `transcode_info`, `subtitle_info`).
6. **Zero new runtime dependencies & zero DB migrations** — reuse Miru's existing Ktor HTTP engine (`SharedMediaServerHttpEngine`), SSRF/origin guards (`MediaServerUrlSafety`, `ServerOriginGuard`), `AdminProbeRateLimiter`, `external_import_key` uniqueness index, write-through rollups, and hardened Distroless image unchanged.
7. **Extensible data-source port** — isolate HTTP fetching behind a `TracearrDataSource` interface so a future Phase 2 (direct read-only PostgreSQL/TimescaleDB via Miru's existing JDBC driver) plugs in without changing `TracearrImporterService` or the mapping/dedup core.

### Explicit Non-Goals (Phase 1)
- **Backup `.zip` / `pg_dump -Fc` upload:** Tracearr's built-in backup (`Settings → Data → Backup`) exports a binary `pg_dump -Fc` archive (`database.dump` + `metadata.json`), and Tracearr applies TimescaleDB columnar compression to `sessions` chunks older than **7 days** (`add_compression_policy('sessions', INTERVAL '7 days')`). Historical rows older than 7 days live in TimescaleDB's proprietary compressed chunk format (`_timescaledb_internal.compress_hyper_*`) and cannot be read without an active PostgreSQL + TimescaleDB engine — and Miru's Distroless container (`base-nossl-debian13:nonroot`) intentionally ships no shell, `libpq`, or `pg_restore`.
- **Direct PostgreSQL connection (`--postgres-url`):** Deferred to a potential Phase 2 follow-up (for offline restored backups or 500k+ play high-speed migrations).
- **Tracearr Public API v1 (`/api/v1/public/*`):** Not supported — v1 uses offset pagination and lacks `accounts[].external_user_id` correlation blocks. If `/api/v2/public/servers` returns `404`, Inspect fails with an actionable error instructing the admin to upgrade Tracearr to a release with Public API v2.
- **Unsupported Tracearr server types (`emby`, `tofa`, `silo`):** Shown as disabled/unsupported in Inspect and skipped; rejected if explicitly mapped.
- **Unsupported media types (`live`, `photo`, `trailer`, `unknown`):** Skipped cleanly and tracked in their own report counter (`historySkippedUnsupportedMedia`).
- **Cross-server `auth_accounts` auto-linking:** Phase 1 imports per-server `users` (and fills `alias` / unset account display names from Tracearr's `identity_name`, matching Tautulli), without creating or modifying `auth_accounts` memberships.
- **Tracearr-only tables:** Violations, trust scores, GeoIP/ASN, download logs, automations, newsletters, requests, and library snapshots are not imported.

---

## 2. Transport & Data-Fidelity Summary (Public API v2)

Tracearr's Public API v2 is mounted at `<baseUrl>/api/v2/public/*` (supporting reverse-proxy subpaths like `https://host/tracearr`) and authenticates with `Authorization: Bearer trr_pub_<token>`.

### Endpoints Consumed
1. **`GET /api/v2/public/servers`**  
   Returns `{ data: [{ server_id, server_name, server_type, status, historical, version, active_streams }], tracearr_version }`.
2. **`GET /api/v2/public/users?include_removed=true&pageSize=100[&cursor=...]`**  
   Cursor-paginated Tracearr human identities, each with `id`, `username`, `identity_name`, `email`, `plex_account_id`, and `accounts[]` (`server_id`, `server_type`, `server_user_id`, `external_user_id`, `username`, `removed_at`).
3. **`GET /api/v2/public/history?server_id=<id>&pageSize=100[&since=<ISO-8601>][&cursor=...]`**  
   Cursor-paginated **pre-grouped resume chains** (`reference_id` = `chain_id` = `COALESCE(s.reference_id, s.id)`), ordered newest-first `(chain_started_at DESC, chain_id DESC)`.

### Known Phase 1 Fidelity Boundaries (Accepted Trade-Offs of Public API v2)
Compared to Tracearr's raw PostgreSQL `sessions` table, Public API v2 omits five optional columns that Miru tolerates as `null`/`0`:
- `pausedDurationSec` → `0` (Tracearr's `duration_ms` already excludes paused time, so `watchedDurationSec` stays exact)
- `player.ipAddress` → `null`
- `player.location` (`lan`/`wan`) → `null`
- `player.playerMachineId` → `null`
- `user.isAdmin` → `false` for newly created users (preserved for existing Miru users; live user sync updates it)
- Short uncounted plays (`duration_ms < 120s && !watched`) are filtered out upstream by Tracearr's `countedSessionSql`.

All core analytics, rollups, Wrapped/Highlights, library attribution, device/platform stats, codec stats, and `TranscodeCauseClassifier` signals are **fully preserved**.

---

## 3. System Architecture & Module Layout

```mermaid
flowchart LR
    UI["Admin Import Tab (TracearrImportPanel.svelte)"] --> Routes["AdminImportRoutes (/api/v1/admin/imports/tracearr/*)"]
    CLI["CLI (ImportCli -> TracearrCli)"] --> Svc
    Routes --> Mgr["TracearrImportJobManager (leaderOnly, async, cancellable)"]
    Mgr --> Svc["TracearrImporterService (reconciliation, mapping, batching)"]
    Svc --> Port["TracearrDataSource (port)"]
    Port --> Client["TracearrPublicApiClient (Ktor + SSRF + OriginGuard + 429 pacing)"]
    Svc --> Repos["MediaServerRepository + UserRepository + AuthAccountRepository + PlaybackHistoryRepository"]
    Svc --> Hooks["onHistoryImported (Wrapped/Highlights cache clear + optimizeQueryPlanner)"]
    Mgr --> Webhooks["WebhookEmitter (import.completed / import.failed, source=tracearr)"]
```

### Package & File Plan

**Backend (`miru-*/src/main/kotlin/app/hononeko/miru/`):**
- `importer/ImportCli.kt` — Unified CLI dispatcher (`miru import tautulli ...` | `miru import tracearr ...`), invoked from `Application.kt` `main()`. Keeps `TautulliCli` backwards-compatible.
- `importer/tracearr/TracearrImportModels.kt` — HTTP DTOs, job state/progress/report models, `TracearrImportOptions`, and internal source models (`TracearrServerInfo`, `TracearrUserIdentity`, `TracearrServerAccount`, `TracearrHistoryItem`).
- `importer/tracearr/TracearrDataSource.kt` — Port interface (`inspect()`, `fetchUsers()`, `streamHistory(serverId, sinceMs, onItem)`), decoupled from HTTP so Phase 2 JDBC can implement it later.
- `importer/tracearr/TracearrPublicApiClient.kt` — Ktor client using `SharedMediaServerHttpEngine` (`Redirect.NEVER`, no cookies), `MediaServerUrlSafety`, `ServerOriginGuard`, Bearer auth, cursor paging, proactive rate pacing, and reactive `429 Retry-After` backoff.
- `importer/tracearr/TracearrImporterService.kt` — Bounded-memory batched importer (`Either<MiruError, TracearrImportReport>` / `either { ... }`), multi-server orchestration, Plex/Jellyfin user reconciliation, `StreamTechRecord` + `TranscodeCauseClassifier` mapping, and `external_import_key` idempotency.
- `importer/tracearr/TracearrImportJobManager.kt` — Single-flight / bounded concurrent async job coordinator, cooperative cancellation, TTL job eviction, ephemeral credential lifecycle, webhook emission.
- `importer/tracearr/TracearrCli.kt` — CLI subcommand `miru import tracearr`.
- `http/AdminImportRoutes.kt` — Mount `/api/v1/admin/imports/tracearr/*` alongside existing `/tautulli/*` routes.
- `webhook/WebhookEvent.kt` & `docs/webhooks.md` — Add additive `source: String = "tautulli"` field to `ImportCompleted` and `ImportFailed` details JSON.
- `Application.kt` — Wire `TracearrImporterService` and `TracearrImportJobManager` into `ServerRuntime`, lifecycle start/stop (leadership handoff), and `registerAuthenticatedRoutes`.
- `miru-api/src/main/resources/openapi/openapi.yaml` — Add `/api/v1/admin/imports/tracearr/*` paths and schemas.

**Frontend (`web/`):**
- `web/src/lib/api/schema.d.ts` (generated via `bun run api:gen`) & `web/src/lib/api/types.ts` (type aliases).
- `web/src/lib/tracearrImport.ts` — Typed API helpers for inspect, job start, job polling (`AbortSignal`), and job cancellation.
- `web/src/lib/components/miru/TracearrImportPanel.svelte` — 3-step guided Tracearr import UI (Connect & Inspect → Map Servers → Dry Run / Run Import + Progress + Per-Server Report).
- `web/src/routes/admin/+page.svelte` — Add `SegmentedControl` (`Tautulli` | `Tracearr`) inside the `Import` tab, rendering the existing Tautulli card or `<TracearrImportPanel />`.

---

## 4. Multi-Server Discovery & Mapping Rules

### Server Eligibility
- **Supported (`plex`, `jellyfin`):** Selectable for import.
- **Unsupported (`emby`, `tofa`, `silo`, or unknown):** Returned by Inspect with `supported = false` and `unsupportedReason`; disabled in UI and rejected with `400 ValidationError` if included in `serverMappings`.

### Target Mapping Modes (`TracearrServerTargetMode`)
Each item in `serverMappings` specifies `{ tracearrServerId, targetMode, miruServerId? }`:
1. **`EXISTING_SERVER`** (`miruServerId` required):
   - Target `MediaServerRecord` must exist (`404` / `400`) and have matching `serverType` (`plex → plex`, `jellyfin → jellyfin`). Cross-type mapping is rejected (`400 ValidationError`).
   - Multiple Tracearr servers *may* map to the same Miru server (useful when a user recreated a server entry in Tracearr and kept the old one as `historical`); `external_import_key` uses globally unique Tracearr chain UUIDs so plays never collide.
2. **`CREATE_PLACEHOLDER`** (`miruServerId` omitted):
   - Creates (or reuses by `machineId = "tracearr-import:$tracearrServerId"`) an offline `MediaServerRecord` with `encryptedToken = null`, `name = tracearrServer.name`, `serverType = tracearrServer.serverType`, `baseUrl = "http://localhost:${if (type == "plex") 32400 else 8096}"`.
   - **Dry-run safety:** Never writes to `media_servers` when `dryRun = true` (uses synthetic ID `"dry-run-server:$tracearrServerId"`).
   - **`MIRU_MAX_MEDIA_SERVERS` compatibility:** Miru's limit (`MediaServerOnboardingService` / `MediaServerRegistry.activeServerCount`) counts only active servers with stored credentials (`!encryptedToken.isNullOrBlank()`), so offline placeholder servers are naturally exempt and do not start live runtimes.

### Auto-Suggestion Heuristics (Inspect Response Only)
Inspect sets `suggestedMiruServerId` (UI pre-fill, never applied silently without confirmation) when:
1. Exactly one configured Miru server matches `serverType`, **or**
2. Exactly one configured Miru server matches both `serverType` and case-insensitive `name`.

---

## 5. Exact Data Mapping Contracts

### 5.1 Users & Plex-Owner Identity Reconciliation

Fetch all Tracearr identities via `GET /api/v2/public/users?include_removed=true&pageSize=100` (building a lookup keyed by `(tracearrServerId, server_user_id)` → `(identity, account)`).

**Reconciling `external_user_id` per `(targetMiruServer, account)`:**
1. **Plex (`serverType == "plex"`):**
   - In Tracearr, a healthy Plex owner account stores local PMS ID `"1"` in `account.external_user_id` and their Plex.tv ID in `identity.plex_account_id` (verified in Tracearr migration `0096`). In Miru (`PlexMapper.kt`), a Plex.tv-connected owner is stored under `users.external_user_id = plexTvUser.id`.
   - Resolution order:
     1. If `rawExtId == "1"` and `identity.plex_account_id` is non-blank → use `identity.plex_account_id`.
     2. Else if `identity.plex_account_id` is non-blank and `miruServerId` already has a user with `external_user_id == plex_account_id` (and none with `rawExtId`) → use `identity.plex_account_id`.
     3. Else if `rawExtId == "1"` and `identity.plex_account_id` is null → if `miruServerId` has a unique existing `isAdmin == true` user whose `username` matches `account.username` (case-insensitive), bind to that user's `external_user_id`; otherwise fall back to `"1"` with a bounded warning.
     4. Otherwise use `rawExtId`.
2. **Jellyfin (`serverType == "jellyfin"`):**
   - Check exact `rawExtId` on `miruServerId`; if absent, check case-insensitive hyphen-stripped match against existing users on `miruServerId`; otherwise normalize via `rawExtId.replace("-", "").lowercase()`.
3. **History-only user upsert (non-destructive):**
   - Collect users referenced by at least one valid, supported-media play per mapped server (skipping Tracearr users with zero qualifying history on that server; live media-server user sync owns current server membership).
   - If a play references a `server_user_id` missing from `/users`, synthesize a fallback user keyed by `tracearr-user:$serverUserId` using `row.user.username` and emit a bounded warning.
   - Upsert mirrors `TautulliImporterService.upsertOrMapUsers`: preserve existing `username`, `displayName`, `email`, `thumbUrl`, `isAdmin`, and `deactivatedAtMs`; fill only missing fields; update `lastSeenAtMs = max(existing, imported)`.
   - Apply Tracearr's `identity_name` via the exact `importName` rules from `TautulliImporterService` (control-char strip, trim, max length `AuthService.MAX_DISPLAY_NAME_LENGTH`, skip if equal to `username` or `displayName`; write to linked account via `setDisplayNameIfUnset` + `onAccountProfileChanged`, else `userRepository.setAliasIfUnset`).

> [!IMPORTANT]
> Because Public API v2 streams history per server without a separate user-activity summary query, we **lazily upsert** each discovered user on first qualifying play (cached in a per-server `Map<serverUserId, miruUserId>`) and flush `max(lastSeenAtMs)` once at the end of each server's stream. That avoids making two full passes over Tracearr's `/history` API.

### 5.2 Supported Media Filtering & Row Validation

For each item returned by `GET /api/v2/public/history`:
1. **Active / unclosed session check:** If `row.stopped_at == null` or `row.state?.lowercase() in setOf("playing", "paused", "buffering")` → increment `historySkippedActive`, skip (not malformed).
2. **Supported media type check:** Normalize `mediaType = row.media_type?.trim()?.lowercase()`.
   - **Allowed:** `setOf("movie", "episode", "track")`.
   - **Anything else** (`"live"`, `"photo"`, `"trailer"`, `"unknown"`, blank, etc.) → increment `historySkippedUnsupportedMedia`, skip (not malformed). Emit a single summary warning per server when `> 0`.
3. **Malformed row checks** (increment `malformedRows` + bounded warning):
   - Missing/blank `reference_id` (chain UUID) and `id`.
   - Missing/blank `media_title`.
   - Missing or unparseable `started_at` ISO-8601 timestamp (`<= 0L`), or unparseable `stopped_at`, or `stoppedAtMs < startedAtMs`.
4. **Missing `rating_key` fallback:** If `row.rating_key` is null/blank (possible on legacy Tracearr-imported rows), fall back to `"tracearr-media:${row.media_id ?: chainId}"` and record a bounded warning so the play is still preserved.

### 5.3 Playback History Field Mapping

| Miru `PlaybackHistoryRecord` Field | Tracearr API v2 Source (`mapHistoryRow`) | Transformation / Rule |
|---|---|---|
| `externalImportKey` | `row.reference_id ?: row.id` | `"tracearr:$miruServerId:$chainId"` (globally unique per server; matches future Phase 2 PG `COALESCE(reference_id, id)`) |
| `serverId` | Mapped `miruServerId` | From `serverMappings` |
| `userId` | `row.user.server_user_id` | Reconciled Miru `users.id` (§5.1) |
| `media.ratingKey` | `row.rating_key` | Trimmed, or fallback `"tracearr-media:${row.media_id ?: chainId}"` |
| `media.mediaType` | `row.media_type` | Lowercase `"movie"` / `"episode"` / `"track"` |
| `media.title` | `row.media_title` | Trimmed |
| `media.grandparentTitle` | `episode` → `row.show_title`; `track` → `row.artist_name` | Trimmed, nullable |
| `media.parentTitle` | `track` → `row.album_name`; `episode` → `row.season_number?.let { "Season $it" }` | Trimmed, nullable |
| `media.parentIndex` | `episode` → `row.season_number`; `track` → `row.disc_number` | Nullable `Int` |
| `media.mediaIndex` | `episode` → `row.episode_number`; `track` → `row.track_number` | Nullable `Int` |
| `media.year` | `row.year` | Nullable `Int` |
| `media.thumbPath` | `row.thumb_path` | Raw server path (never `poster_url`, which points to Tracearr's image proxy) |
| `media.librarySectionKey` | `row.library_id` | Trimmed, nullable |
| `media.durationMs` | `row.total_duration_ms` | Coerced `>= 0L` |
| `startedAtMs` | `row.started_at` | `Instant.parse(...).toEpochMilli()` |
| `stoppedAtMs` | `row.stopped_at` | `Instant.parse(...).toEpochMilli()` |
| `watchedDurationSec` | `row.duration_ms` | `(durationMs.coerceAtLeast(0L) / 1000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()`; if `row.duration_ms == null`, fallback `((stoppedAtMs - startedAtMs) / 1000L)` |
| `pausedDurationSec` | — | `0` (not exposed by API v2; `duration_ms` already excludes pause time) |
| `viewOffsetMs` | `row.progress_ms` | Coerced `>= 0L` (plus Tautulli-style track offset fallback when `isTrack && durationMs > 0 && viewOffsetMs == 0`) |
| `completionPercent` | `row.percent_complete` | If present, coerced `[0.0, 100.0]`; else `calculateCompletionPercent(effectiveViewOffsetMs, durationMs)` |
| `isWatched` | `row.watched` | `row.watched || completionPercent >= watchedThresholdPercent.toDouble()` |
| `player.playerName` | `row.player ?: row.device` | Trimmed, nullable |
| `player.playerProduct` | `row.product` | Trimmed, nullable |
| `player.playerPlatform` | `PlayerPlatformNormalizer.resolvePlatform(...)` | Inputs: `platform = row.platform`, `product = row.product`, `title = row.player ?: row.device` |
| `player.playerMachineId` | — | `null` |
| `player.ipAddress` | — | `null` |
| `player.location` | — | `null` |

### 5.4 Stream Technical Telemetry & Transcode Causes

| Miru `StreamTechRecord` Field | Tracearr API v2 Source | Transformation / Rule |
|---|---|---|
| `videoDecision` | `row.video_decision` | `"directplay"` → `"direct_play"`, `"copy"` → `"direct_stream"`, `"transcode"` → `"transcode"` |
| `audioDecision` | `row.audio_decision` | Same normalization |
| `streamDecision` | `row.is_transcode`, `videoDecision`, `audioDecision`, `transcode_info?.containerDecision` | `"transcode"` if video/audio is `"transcode"` or `is_transcode == true` (unless video+audio are non-transcode & container is `"copy"`, which is `"direct_stream"`); `"direct_stream"` if any decision is `"direct_stream"` or `containerDecision == "copy"`; else `"direct_play"` |
| `hwTranscode` | `transcode_info?.hwDecoding`, `transcode_info?.hwEncoding` | `isVideoTranscode && (!hwDecoding.isNullOrBlank() \|\| !hwEncoding.isNullOrBlank())` |
| `videoCodec` | `row.source_video_codec` | Lowercase/known codec (never falls back to output codec when video transcoded) |
| `transcodeVideoCodec` | `row.stream_video_codec` | Populated only when `videoDecision == "transcode"` |
| `audioCodec` | `row.source_audio_codec` | Lowercase/known codec |
| `transcodeAudioCodec` | `row.stream_audio_codec` | Populated only when `audioDecision == "transcode"` |
| `videoResolution` | `row.source_video_width`, `row.source_video_height`, `row.resolution` | Normalized lowercase tier (`"8k"`, `"4k"`, `"1440p"`, `"1080p"`, `"720p"`, `"480p"`, `"sd"`) via `LibraryNormalizer` |
| `transcodeVideoResolution` | `stream_video_details?.width`, `stream_video_details?.height` | Populated only when `videoDecision == "transcode"` |
| `bandwidthKbps` | `row.bitrate` | Tracearr stores `sessions.bitrate` in **kbps** for both Plex and Jellyfin (verified in `jellyfinEmbyUtils.ts` `getBitrate()` & Plex parser) → direct `takeIf { it > 0 }` |
| `container` | `transcode_info?.sourceContainer` | Lowercase/known |
| `transcodeContainer` | `transcode_info?.streamContainer` | Populated only when `streamDecision != "direct_play"` |
| `subtitleDecision` | `subtitle_info?.decision` | Trimmed lowercase (`"burn"`, `"copy"`, `"transcode"`) |
| `subtitleCodec` | `subtitle_info?.codec` | `TranscodeCauseClassifier.normalizeSubtitleCodec(...)` |
| `audioChannels` | `row.source_audio_channels` | `takeIf { it > 0 }` |
| `transcodeAudioChannels` | `stream_audio_details?.channels` | `takeIf { it > 0 && audioDecision == "transcode" }` |
| `hdrToneMapped` | `source_video_details?.dynamicRange`, `stream_video_details?.dynamicRange` | `isVideoTranscode && isHdr(src) && isSdrOrNull(dst)` |
| `serverTranscodeReasons` | `transcode_info?.reasons` | Joined comma-separated non-blank tokens (feeds Jellyfin `TranscodeReasons` straight into `TranscodeCauseClassifier`) |

`primaryTranscodeCause` and `transcodeCauses` are computed via `TranscodeCauseClassifier.classify(streamTech, mediaType)`.

---

## 6. HTTP API & OpenAPI Contract

All endpoints live under `/api/v1/admin/imports/tracearr` inside `AdminImportRoutes.kt`:

### `POST /api/v1/admin/imports/tracearr/inspect`
- **Auth & Guards:** `requireAdmin`, `AdminProbeRateLimiter("tracearr-inspect")` (works on any node; read-only outbound probe).
- **Request (`InspectTracearrRequest`):**
  ```json
  {
    "baseUrl": "http://tracearr:3000",
    "apiToken": "trr_pub_..."
  }
  ```
- **Response `200 OK` (`InspectTracearrResponse`):**
  ```json
  {
    "tracearrVersion": "2.4.1",
    "servers": [
      {
        "tracearrServerId": "550e8400-e29b-41d4-a716-446655440000",
        "name": "Main Plex",
        "serverType": "plex",
        "historical": false,
        "version": "1.41.5",
        "supported": true,
        "unsupportedReason": null,
        "suggestedMiruServerId": "srv-1"
      },
      {
        "tracearrServerId": "660e8400-e29b-41d4-a716-446655440001",
        "name": "Emby Test",
        "serverType": "emby",
        "historical": false,
        "version": "4.8.10",
        "supported": false,
        "unsupportedReason": "Miru currently supports Plex and Jellyfin servers only.",
        "suggestedMiruServerId": null
      }
    ],
    "miruServers": [
      { "id": "srv-1", "name": "Main Plex", "serverType": "plex" }
    ]
  }
  ```
- **Errors (RFC 7807):** `400` invalid URL / blocked SSRF host / blank token, `401`/`403` upstream Tracearr rejected token (`UpstreamError` mapped cleanly with actionable message), `422` / `400` Tracearr Public API v2 not found (`404` upstream), `429` probe rate limit exceeded, `502`/`504` Tracearr unreachable.

### `POST /api/v1/admin/imports/tracearr/jobs`
- **Auth & Guards:** `requireAdmin`, `leaderOnly`, `AdminProbeRateLimiter("tracearr-job")`.
- **Request (`StartTracearrImportRequest`):**
  ```json
  {
    "baseUrl": "http://tracearr:3000",
    "apiToken": "trr_pub_...",
    "dryRun": true,
    "sinceMs": null,
    "serverMappings": [
      {
        "tracearrServerId": "550e8400-e29b-41d4-a716-446655440000",
        "targetMode": "EXISTING_SERVER",
        "miruServerId": "srv-1"
      }
    ]
  }
  ```
- **Validation:** `serverMappings` non-empty, no duplicate `tracearrServerId` entries, valid `baseUrl` (SSRF check), non-blank `apiToken`, `sinceMs` (if set) `> 0L`, concurrency cap (`maxConcurrentJobs = 1`, returns `409 Conflict` if a Tracearr import is already running).
- **Response `202 Accepted` (`TracearrImportJobResponse`):**
  ```json
  {
    "jobId": "job-uuid",
    "dryRun": true,
    "status": "RUNNING",
    "progress": {
      "phase": "CONNECTING",
      "serversCompleted": 0,
      "serversTotal": 1,
      "currentServerName": null,
      "rowsRead": 0,
      "historyImported": 0,
      "historySkippedDuplicate": 0,
      "historySkippedUnsupportedMedia": 0,
      "historySkippedActive": 0,
      "malformedRows": 0,
      "rateLimitWaitMs": 0
    },
    "report": null,
    "error": null,
    "startedAtMs": 1765120000000,
    "finishedAtMs": null
  }
  ```

### `GET /api/v1/admin/imports/tracearr/jobs/{jobId}`
- **Auth & Guards:** `requireAdmin`, `leaderOnly`.
- **Response `200 OK`:** `TracearrImportJobResponse`. When `status == "COMPLETED"`, `report` contains:
  ```json
  {
    "dryRun": false,
    "tracearrVersion": "2.4.1",
    "usersDiscovered": 18,
    "usersUpserted": 18,
    "historyRowsRead": 12450,
    "historyImported": 12100,
    "historySkippedDuplicate": 120,
    "historySkippedUnsupportedMedia": 228,
    "historySkippedActive": 2,
    "malformedRows": 0,
    "servers": [
      {
        "tracearrServerId": "550e8400-e29b-41d4-a716-446655440000",
        "tracearrServerName": "Main Plex",
        "serverType": "plex",
        "miruServerId": "srv-1",
        "createdPlaceholder": false,
        "usersDiscovered": 18,
        "usersUpserted": 18,
        "historyRowsRead": 12450,
        "historyImported": 12100,
        "historySkippedDuplicate": 120,
        "historySkippedUnsupportedMedia": 228,
        "historySkippedActive": 2,
        "malformedRows": 0
      }
    ],
    "warnings": []
  }
  ```

### `DELETE /api/v1/admin/imports/tracearr/jobs/{jobId}`
- **Auth & Guards:** `requireAdmin`, `leaderOnly`.
- Cooperatively cancels a `RUNNING` job (awaits join up to `2s`) or removes a finished job snapshot. Returns `204 No Content` (or `404` if unknown).

### Webhook Integration
- Emit `WebhookEvent.ImportCompleted` and `WebhookEvent.ImportFailed` from `TracearrImportJobManager` on job finish/failure (not on cancellation, matching Tautulli).
- Add `val source: String = "tautulli"` to both `ImportCompleted` and `ImportFailed`, serialized into `detailsFor(...)` as `"source": source`. Update `docs/webhooks.md` and `WebhookRailTest.kt`.

---

## 7. CLI Specification (`miru import tracearr`)

Refactor `Application.kt` `args.firstOrNull() == "import"` to call `ImportCli.run(args.drop(1))`, supporting both `tautulli` (unchanged) and `tracearr`:

```bash
# Discover servers in Tracearr and print IDs/types/names
miru import tracearr \
  --url http://tracearr:3000 \
  --token-env TRACEARR_API_TOKEN \
  --list-servers

# Dry-run or import specific servers
miru import tracearr \
  --url http://tracearr:3000 \
  --token-env TRACEARR_API_TOKEN \
  --map <tracearrServerId>=<miruServerId> \   # repeatable
  [--map <tracearrServerId>=placeholder] \    # opt-in offline placeholder server
  [--auto-map] \                              # auto-maps unambiguous Plex/Jellyfin servers
  [--since 2025-01-01T00:00:00Z] \
  [--dry-run]
```

- **Token resolution precedence:** `--token-env <VAR>` (recommended) → `--token <RAW>` → `TRACEARR_API_TOKEN` env var. Never printed to stdout/stderr.
- Prints aggregate + per-server summary and bounded warnings; returns exit code `0` on success, `1` on validation/connection/import error.

---

## 8. Frontend UX Design (`web/`)

Inside **Admin → Import** (`web/src/routes/admin/+page.svelte`):
- Add a top-level `$components/ui/SegmentedControl` (`Tautulli` | `Tracearr`) so both importers share the single Import tab without cluttering admin navigation.
- Render `<TracearrImportPanel servers={serversStore.servers} onImported={...} />`:
  1. **Connect card:** Base URL input + Public API Key password input (`autocomplete="off"`) + **Connect & Inspect** button + subtle hint (*Tracearr → Settings → API Keys*).
  2. **Server Mapping card** (shown after Inspect succeeds):
     - Header with Tracearr version tag & **Change Connection** button.
     - Rows for every discovered Tracearr server:
       - Supported (`plex`/`jellyfin`): include checkbox, server name, `ServerBadge` (`Plex` / `Jellyfin`), optional `Historical` tag, and `$components/ui/Select` target dropdown (filtered to matching Miru server type + *"Create offline historical server"*).
       - Unsupported (`emby`/`tofa`/`silo`): muted row with `Tag` (*"Unsupported"*).
     - Collapsible **Options**: optional **Import plays since** `$components/ui/DatePicker` + brief Tautulli-overlap tip for Plex servers.
     - Action bar: **Dry Run Preview** (`outline`), **Run Import** (`primary`), and **Cancel** (when running).
  3. **Live Progress & Report:**
     - Accessible `role="progressbar"` with current server name (`Server 1 of 2 · Main Plex`), phase, live counts (`Read`, `Imported`, `Duplicates`, `Unsupported skipped`), and an informational note whenever `rateLimitWaitMs > 0` ("Pacing for Tracearr API rate limit…").
     - Final report with aggregate KPI grid + per-server breakdown table + collapsible warnings drawer.
     - Invalidates relevant `routeCache` prefixes (`history`, `stats`, `users`, `servers`, `wrapped`, `highlights`) after a non-dry-run import with `historyImported > 0` or created placeholder servers.

---

## 9. Rate Limiting, Resilience & Security Controls

### Rate-Limit Pacing & Retries (`TracearrPublicApiClient`)
- Tracearr defaults to `240 req/min` (`publicApiRateLimitPerMinute`) per token with `pageSize <= 100`.
- **Proactive pacing:** Pace sequential page requests with a light ~250–300ms minimum spacing (up to ~200 req/min) to stay comfortably under Tracearr's default ceiling without tripping `429` bursts.
- **Reactive `429` / transient retry:** On HTTP `429`, honor `Retry-After` (clamped `1s..60s`, default `5s`) and accumulate `rateLimitWaitMs` in job progress; on `502`/`503`/`504` or transient socket timeout, retry up to `4` times with exponential jittered backoff (`1s`, `2s`, `4s`, `8s`), checking `ensureActive()` before every delay.
- **Bounded memory:** Process 100-row API pages into `BatchImportState` (`batchSize = 2_500`), flushing per server via `PlaybackHistoryRepository.insertBatchIfAbsentByImportKey`. Peak memory stays `< 10 MiB` even for 200k+ plays.
- **Throughput envelope:** 10k plays ≈ `30–40s`; 100k plays ≈ `5–6 min`; re-runs after interruption resume cleanly via `external_import_key` idempotency.

### Security & Privacy Controls
- **SSRF:** Validate `baseUrl` via `MediaServerUrlSafety.validateAndResolveBaseUrl(..., provider = "tracearr")` on both `/inspect` and `/jobs` (and validate URL syntax in CLI).
- **Origin pinning & no redirects:** Build per-request/per-job Ktor client over `SharedMediaServerHttpEngine` (`Redirect.NEVER`, no cookies) with `ServerOriginGuard` pinned to the validated `baseUrl` origin so redirects can never exfiltrate `Authorization: Bearer trr_pub_...`.
- **Zero credential persistence:** `apiToken` is held only in memory for the single `/inspect` call or the running job coroutine, never written to DB or disk, redacted in `toString()`, and scrubbed from error strings.
- **Auth & HA:** `requireAdmin` enforced by `verifyApiRouteAuthPolicies`; `leaderOnly` on `/jobs/*`; `AdminProbeRateLimiter` on `/inspect` and `/jobs`; fits within existing `64 KiB` JSON body limit.

---

## 10. Testing & Verification Matrix

| Suite | Coverage |
|---|---|
| `TracearrPublicApiClientTest` (Kotest + Ktor `MockEngine`) | Subpath `baseUrl`, Bearer header, cursor pagination across multiple pages, `since` ISO-8601 query param, `401`/`403` auth errors, `404` v1-only error, `429 Retry-After` pacing + progress reporting, transient `503` retry, `Redirect.NEVER` & SSRF rejection, token redaction in errors/`toString()`. |
| `TracearrImporterServiceTest` (Kotest) | Multi-server Plex + Jellyfin import, Plex owner `"1"` → `plex_account_id` + admin-username fallback reconciliation, Jellyfin UUID normalization, unsupported media types (`live`/`photo`/`trailer`/`unknown`) skipped & counted separately from `malformedRows`, active sessions skipped, music (`artist_name`/`album_name`/`track_number`/`disc_number`) & episode hierarchy, `StreamTechRecord` + `TranscodeCauseClassifier` (HW, HDR tone-mapping, subtitle burn-in, Jellyfin `reasons`), `CREATE_PLACEHOLDER` dry-run vs real idempotent reuse, cross-type mapping rejection, `identity_name` alias rules, idempotent re-run, `onHistoryImported` callback. |
| `TracearrImportJobManagerTest` (Kotest) | Async job lifecycle (`CONNECTING` → `READING_USERS` → `IMPORTING_HISTORY` → `DONE`), concurrency cap (`409`), cooperative cancellation (`DELETE`), TTL eviction, `stop()` shutdown cleanup, `ImportCompleted`/`ImportFailed` webhooks with `source = "tracearr"`. |
| `AdminImportRoutesTest` (Kotest + Ktor test host) | `requireAdmin` (401/403), `leaderOnly` (503 + `Retry-After`), `AdminProbeRateLimiter` (429), RFC 7807 validation errors, happy-path inspect → start → poll → delete. |
| `ImportCliTest` / `TracearrCliTest` (Kotest) | `miru import tautulli` backwards compatibility, `miru import tracearr --list-servers`, `--token-env`, `--map`, `--auto-map`, `--since`, `--dry-run`. |
| Dual-DB Persistence (`Sqlite` + `Postgres` Testcontainers) | End-to-end `TracearrImporterService` against real SQLite and PostgreSQL verifying rollups, star-schema dimensions, and snapshot invalidation. |
| Frontend & E2E | Vitest (`tracearrImport.test.ts`, `TracearrImportPanel.test.ts`, admin tab switch test); Playwright E2E with mock Tracearr server (`web/e2e/helpers/mock-tracearr.ts`) + WCAG 2.2 AA (`web/e2e/accessibility.spec.ts`). |
| Repo Gates | `./gradlew check koverXmlReport koverVerify` (>= 80% changed-line coverage), `./gradlew integrationTest`, `cd web && bun run api:gen && bun run api:check && bun run check && bun run test && bun run build`, `bun .context/sync-inventory.mjs --check`. |

---

## 11. Implementation Order (Single Cohesive PR)

1. **Models & Port:** `TracearrImportModels.kt` + `TracearrDataSource.kt`.
2. **HTTP Client:** `TracearrPublicApiClient.kt` + `TracearrPublicApiClientTest.kt`.
3. **Core Service:** `TracearrImporterService.kt` + `TracearrImporterServiceTest.kt` (unit + dual-DB).
4. **Job Manager & Webhooks:** `TracearrImportJobManager.kt`, `WebhookEvent.kt` (`source` field), `docs/webhooks.md`, tests.
5. **Routes, Wiring & OpenAPI:** `AdminImportRoutes.kt`, `Application.kt`, `openapi.yaml`, `AdminImportRoutesTest.kt`.
6. **CLI:** `ImportCli.kt`, `TracearrCli.kt`, `Application.kt` `main()` dispatch, tests.
7. **Frontend:** `bun run api:gen`, `types.ts`, `tracearrImport.ts`, `TracearrImportPanel.svelte`, `admin/+page.svelte`, Vitest & Playwright E2E tests.
8. **Context & Docs:** Update `.context/domains/http-api-and-services.md` & `.context/domains/frontend-web.md`, run `bun .context/sync-inventory.mjs --check` and full backend/frontend verification gates.
