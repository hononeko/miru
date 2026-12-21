# ADR-004: Native Media Server History Import & Cross-Server Deduplication

> **Status:** Implemented  
> **Date:** 2026-12-20  
> **Scope:** `miru-core` (`adapter/`, `importer/core/`, `persistence/repository/`), `miru-persistence` (`ExposedHistoryReadRepository`, `MediaGraphQueries`), `miru-api` (`AdminImportRoutes`, `ServerDtos`, `openapi.yaml`), `miru-app` (`adapter/{plex,jellyfin,silo}`, `importer/server/`, `runtime/`), `web/` (`ServerHistoryImportPanel`, `AddServerModal`, `admin/+page.svelte`, `history/+page.svelte`)  
> **Related Work:** `MRU-280` (semantic cross-server dedup & adapter contract), `MRU-281` (Plex & Jellyfin native history exporters), `MRU-282` (Silo `/api/v2` watch-history spike), `MRU-283` (Silo native history exporter), `MRU-284` (server history importer service, HTTP API & CLI), `MRU-285` (Media Server history import UI & onboarding handoffs), `MRU-290` (semantic dedup short-span fix, Plex/Jellyfin hydration & adapter boundary hardening), [`docs/architecture/tracearr-import.md`](tracearr-import.md), [`docs/architecture/adr-003-external-integrations-and-api-edges.md`](adr-003-external-integrations-and-api-edges.md), [`DESIGN.md`](../../DESIGN.md), [`PRODUCT.md`](../../PRODUCT.md), [`docs/integrating.md`](../integrating.md)

---

## 1. Decision

1. **Add capability-gated native watch-history export to `MediaServerAdapter` and feed it through Miru's existing `CanonicalHistoryImportPort` ACL.** Extend `MediaServerCapabilities` with `historyExportMode` (`NONE`, `PER_PLAY_LOG`, `LAST_PLAYED_ONLY`) and add paginated `fetchPlaybackHistory(...)` to `MediaServerAdapter`. Translate upstream records into `CanonicalImportRecord.Play` via a provider-agnostic `MediaServerHistoryImporterService`, reusing Miru's existing normalization, transcode enrichment, batching, write-through rollups, and post-import cache/snapshot invalidation with **zero new database tables or Flyway migrations in Phase 1**.
2. **Target three providers in Phase 1 with explicit fidelity tiers and respect server library exclusions:**
   - **Plex** (`PER_PLAY_LOG`): paginated `/status/sessions/history/all` hydrated in bulk from Miru's `media_items_cache` (external GUIDs & runtimes) and Plex's `/devices` roster (player/platform names).
   - **Silo** (`PER_PLAY_LOG`): keyset-paginated `GET /api/v2/admin/playback-history` (already permitted by Miru's existing `admin:monitor:read` scope) with full measured watch time and stream/transcode route facts *(verified in `MRU-282`)*.
   - **Jellyfin stock `UserData`** (`LAST_PLAYED_ONLY`): imports a single most-recent play per item with a valid `LastPlayedDate`, skipping timestamp-less `Played = true` items and disclosing fidelity limits upfront. Third-party Jellyfin Playback Reporting plugin support is deferred (§9).
   - All three providers honor `server_excluded_libraries` and skip active in-progress sessions.
3. **Use two-tier deduplication with semantic cross-server matching — never blind upstream provenance filtering.** Keep Tier 1 exact `external_import_key` idempotency and add Tier 2 semantic matching inside the canonical import pipeline on **(canonical viewer + canonical `media_entity_id` + playback time window)**. Explicitly reject blindly skipping upstream rows tagged as "imported" (e.g., Silo rows imported from Plex), because an upstream server may have imported history from an *unrelated* server not connected to Miru.
4. **Keep imports strictly append-only (skip on match) and design an Operate-mode UI grounded in `DESIGN.md` ("The Watchful Tabby") that guides admins to import the richest/oldest source first.** Never mutate or downgrade an existing richer play (live Miru, Tautulli, or Tracearr) when a sparser native import overlaps it. Surface non-blocking contextual onboarding handoffs (`AddServerModal` completion + `/history` empty state), a structured pre-flight readiness checklist (fidelity, deep library sync with inline trigger, unlinked users linking to `/users`), and a dry-run preview with a **per-user breakdown** that catches unlinked accounts before a single row is written.

---

## 2. Context, Priorities & Non-Goals

### Priorities
1. **Priority 1 — Direct onboarding without Tautulli or Tracearr:** Many Miru users connect Plex, Silo, or Jellyfin directly without ever having run Tautulli or Tracearr. Today, Miru only records live playback sessions going forward, leaving fresh installations with empty history, analytics, and Wrapped timelines.
2. **Priority 2 — Clean server-to-server migrations:** Users increasingly migrate from one media server to another using officially supported importers (for example: using Plex for years with Tautulli or Miru, installing Silo, connecting Silo to Miru, and running Silo's native "import watch history from Plex" feature). If the admin later triggers a native history import from Silo into Miru, Miru must not double-count plays it already holds from Plex (whether live-tracked, Tautulli/Tracearr-imported, or Plex-native-imported).

### Why Existing Deduplication Is Insufficient
Today, `CanonicalImportKeyBuilder` (`miru-core/.../importer/core/CanonicalHistoryImportPort.kt`) scopes `external_import_key` strictly to `<source>:<serverId>:<nativeId>`, and live-tracked Miru plays do not set `external_import_key` at all.

In a transitive migration chain (`Plex → Miru`, `Plex → Silo`, `Silo → Miru`), **every server-local identifier changes**:
- `server_id` differs (Plex vs. Silo).
- `user_id` / `external_user_id` differs (Plex account ID vs. Silo profile UUID).
- `rating_key` differs (Plex numeric key vs. Silo content UUID).
- Native play ID differs (Silo mints new history IDs during its Plex import).
- Timestamp granularity and stream telemetry drift (Plex native history exposes a single second-resolution `viewedAt` with no codecs or transcode info, whereas Miru's existing row may be a full live or Tautulli play with `started_at_ms`, `stopped_at_ms`, `paused_duration_sec`, player, and stream tech).

### Why Blind Upstream Provenance Skipping Is Rejected
A tempting shortcut is to skip any Silo row marked `source = "plex_import"` whenever a Plex server exists in Miru. **This is a trap:** an upstream server having an "imported" flag does not guarantee the row came from a Plex server that is actually connected to Miru (e.g., a user may have imported a decommissioned Plex server into Silo while connecting a different Plex server — or only Silo — to Miru). Blindly skipping imported rows would silently drop legitimate watch history. Semantic matching against what Miru *actually holds* avoids this trap entirely.

### Operational Disclaimer & Explicit Non-Goals (Phase 1)
Miru designs for valid onboarding flows and officially supported server-to-server migrations. Unconventional or out-of-order setups (such as importing from a second server before linking user accounts, running external scripts that overwrite watch dates with `now()`, or importing across unlinked servers with severely skewed clocks) may produce duplicate or imprecise entries and are accepted operational edge cases.

Explicitly out of scope for Phase 1:
- **In-place sparse-to-rich row upgrades:** Updating an earlier sparse native play when Tautulli or Tracearr is imported later requires rewriting fact rows and write-through rollup deltas (`daily_*`, `hourly_*`, `monthly_*`, `yearly_*`). Phase 1 stays strictly append-only.
- **Timestamp-less "Mark as Watched" states:** Items marked watched with no play timestamp (common in Jellyfin `UserData` when manually toggled) are never inserted into `playback_history` with synthetic `now()` timestamps, which would corrupt heatmaps, timelines, and Wrapped years.
- **Automatic background history polling:** Native server history import is an explicit, admin-initiated job with pre-flight checks and dry-run preview; ongoing tracking remains exclusively in `SessionReconciler` + `SessionStateEngine`.
- **Automatic `auth_accounts` linking during import:** Cross-server user linking remains owned by `EmailMediaUserLinker` and **People** (`/users`) so RBAC boundaries are never silently broadened.
- **Jellyfin Playback Reporting plugin:** Deferred to a future phase (see §3.1 and §9).

---

## 3. Provider Contracts & Fidelity Matrix

| Provider | `historyExportMode` | Upstream Source | Timestamps & Duration | Telemetry Fidelity | Key Caveats & Filtering Rules |
|---|---|---|---|---|---|
| **Plex** | `PER_PLAY_LOG` | Paginated `GET /status/sessions/history/all` (`X-Plex-Container-Start`/`Size`, `sort=viewedAt:desc`, optional inclusive `viewedAt>=<epochSec>`) + single upfront `GET /devices` | Point-in-time `viewedAt` (epoch seconds). Hydrate `durationMs`, `parentIndex`/`mediaIndex`, and external GUIDs (including `grandparentExternalGuids`) in bulk from Miru's `media_items_cache`; when `durationMs > 0`, derive `stoppedAtMs = viewedAtMs`, `startedAtMs = max(1, viewedAtMs - durationMs)`, `watchedDurationSec = durationMs / 1000`. If item is deleted/uncached (`durationMs == 0`), store point-in-time (`startedAtMs = stoppedAtMs = viewedAtMs`, `watchedDurationSec = 0`). | No stream decision, codecs, bitrate, IP, or pause time (`streamDecision = "direct_play"` fallback). `GET /devices` resolves `deviceID` → `playerName`, `playerProduct`, `playerPlatform`. | Filter to supported media types (`movie`, `episode`, `track`). Skip rows in `server_excluded_libraries`. Reconcile Plex owner accountID `"1"` consistently with `fetchUserRoster()` (never fall back to local `"1"` when `plex.tv` is configured and transiently unreachable). |
| **Silo** | `PER_PLAY_LOG` | Keyset-paginated `GET /api/v2/admin/playback-history` (`limit` max `200`, opaque `cursor`, `ended_after` / `started_after` RFC 3339 pushdown, no `offset`, no total count) + `GET /api/v2/admin/playback-history/capabilities` via `probePlaybackHistoryAvailability()`. Admitted by `admin:monitor:read` (and unscoped admin keys). | `started_at`, `ended_at` (RFC 3339), `completed`, `end_position_seconds`, `duration_seconds`. When `measured == true`, carries exact `played_seconds` (excluding pauses/seeks/buffering) and `paused_seconds`; when `measured == false`, fall back to wall-clock `(ended_at - started_at)`. | **Full telemetry** (Tautulli-grade): `client_ip`, `device_id`, `device_platform`, `client_name`, `play_method`, `video_decision`, `audio_decision`, `subtitle`, `route_facts_recorded` (`target_*`, `output_container`, `transcode_hw_accel`, `tone_map_mode`, `adaptation_reasons`, `stream_location`), plus joined `source_*` codecs/resolution/bitrate/HDR and `library_id`. | Native `session_id` is unique per finalized attempt. Map `profile_id` (fallback `user_id`) per `SiloMapper.mapStreamUser`. Skip items with empty `media_title` (deleted from catalog without fallback) or `library_id` in `excludedSectionKeys`. Hydrate external GUIDs from `media_items_cache` (not on entry). **Two-store note (§3.2):** Silo's Plex/Jellyfin history importer writes only to per-profile `userstore`, never `admin_playback_history` — so this endpoint exports genuine Silo streams only. |
| **Jellyfin (stock)** | `LAST_PLAYED_ONLY` | Per-selected-user (`allowedExternalUserIds` pushdown), per-non-excluded-section paginated `GET /Users/{userId}/Items?ParentId={sectionKey}&Filters=IsPlayed&Recursive=true&IncludeItemTypes=Movie,Episode,Audio&SortBy=DatePlayed&SortOrder=Descending&Fields=ProviderIds,RunTimeTicks,SeriesId,SeasonId,IndexNumber,ParentIndexNumber,ProductionYear` | `UserData.LastPlayedDate` only (single most-recent play per item). Derive `stoppedAtMs = lastPlayedMs` and interval from `RunTimeTicks` when `> 0`. Stop paging early once `LastPlayedDate < sinceMs`. | No stream decision, codecs, player, IP, or earlier rewatch timestamps (`UserData.PlayCount > 1` still produces **one** dated play). Item-level `ProviderIds` (TMDB/TVDB/IMDb) returned on every item; episode show-level `grandparentProviderGuid` is hydrated from `media_items_cache` after deep library sync. | Querying per selected user and non-excluded `sectionKey` honors `server_excluded_libraries` and populates `librarySectionKey` without fetching unselected users. **Skip** any item where `LastPlayedDate` is null/unparseable (`playsSkippedMissingTimestamp`). Never fabricate dates from `DateCreated` or `now()`. |

### 3.1 Jellyfin Source Options Evaluated
Four Jellyfin history sources were evaluated against Jellyfin's three competing overlap paths (**already in Miru**, **Tracearr → Miru**, and **Jellyfin → Silo → Miru**):

| Option | Decision | Rationale |
|---|---|---|
| **A. Stock `UserData` (`LastPlayedDate`)** | **Chosen (Phase 1)** | Zero plugins or extra setup; works on every stock Jellyfin server using the existing admin API key; returns canonical `ProviderIds` (TMDB/TVDB/IMDb) and `RunTimeTicks` on every item. Deduplicates cleanly against live Miru plays, Tracearr imports, and Silo's Jellyfin import (which reads the same `LastPlayedDate`). |
| **B. Playback Reporting plugin API** (`jellyfin-plugin-playbackreporting`) | **Deferred (§9)** | Provides full per-play history (`DateCreated`, `PlayDuration`, client/device, `DirectPlay`/`Transcode`), but requires a non-default plugin and relies on its admin SQL endpoint (`submit_custom_query`) for row-level export. Cleanly addable later as an auto-detected upgrade with Option A fallback for pre-plugin items. |
| **C. Playback Reporting backup upload (`.tsv` / SQLite)** | **Deferred (§9)** | Useful only for offline/decommissioned Jellyfin servers that previously ran the plugin; adds manual export friction not needed for live servers. |
| **D. Stock Activity Log (`/System/ActivityLog/Entries`)** | **Rejected** | Unstructured `ShortOverview` text events (`VideoPlayback` / `VideoPlaybackStopped`), no duration or playback method, fragile start/stop pairing on unclean stops, and subject to retention pruning. |

### 3.2 Silo Two-Store Finding (`MRU-282` Spike Verification)
Direct inspection of `Silo-Server/silo-server` (`internal/apiv2/admin_playback_history.go`, `internal/api/middleware/api_key_scopes.go`, `internal/historyimport/service.go`, and `internal/watchstate/service.go`) confirmed three load-bearing facts:
1. **`admin:monitor:read` already permits `GET /api/v2/admin/playback-history` and `/capabilities`:** Existing least-privilege Miru Silo API keys work out of the box (HTTP `403` `"API key scopes do not permit this route"` occurs only if a key omits `admin:monitor:read` or is profile-bound).
2. **Full stream telemetry & measured watch time:** `AdminPlaybackHistoryEntry` carries `session_id`, `started_at`/`ended_at`, measured `played_seconds`/`paused_seconds` (when `measured == true`), `client_ip`, `device_id`/`device_platform`/`client_name`, `video_decision`/`audio_decision`, `subtitle`, `route_facts_recorded` (`target_*`, `transcode_hw_accel`, `tone_map_mode`, `adaptation_reasons`, `stream_location`), joined `source_*` file specs, and `library_id` — mapping nearly 1:1 onto `SiloMapper`. External GUIDs (`tmdb_id`/`tvdb_id`/`imdb_id`) are omitted from history entries and are hydrated in bulk from Miru's `media_items_cache`.
3. **Silo separates streamed playback logs from imported watch state:** Silo's native Plex/Jellyfin/Emby history importer (`internal/historyimport`) writes only to per-profile `userstore` (`watch_history` / `watch_progress`, exposed solely to the acting profile via `GET /api/v2/history` under `watch:read`) and **never** writes into `admin_playback_history`. Consequently:
   - `GET /api/v2/admin/playback-history` exports **only plays genuinely streamed on Silo**, eliminating any `Plex → Silo → Miru` feedback loop even before Tier 2 dedup runs.
   - To import prior Plex or Jellyfin history into Miru, admins must import directly from Plex, Jellyfin, Tautulli, or Tracearr (Silo's UI fidelity copy states this plainly).
   - `SemanticDeduplicator` remains essential for Silo to deduplicate `/api/v2/admin/playback-history` against Miru's own live-tracked Silo plays (which have no `external_import_key`) and cross-server Tracearr/multi-server overlaps.

### 3.3 Bulk Metadata Hydration & Exclusions
Before streaming plays into `CanonicalHistoryImportPort`, `MediaServerHistoryImporterService`:
1. Loads `server_excluded_libraries` for the target `serverId` so excluded sections are skipped consistently with live monitoring (`ExcludedLibrarySessionFilter`) and library sync (`LibraryStatsCollector`).
2. Loads a lightweight per-server lookup from Miru's existing `media_items_cache` (`ratingKey → (durationMs, parentIndex, mediaIndex, providerGuid, externalGuids, grandparentProviderGuid, grandparentExternalGuids, librarySectionKey, year, thumbPath)`) in one read query. This avoids N+1 upstream metadata lookups (critical for Plex's compact history rows) and enriches `CanonicalImportMedia` with season/episode indices and canonical external GUIDs (including multi-scheme show GUIDs) whenever a deep library sync has run.
3. Loads currently active `(ratingKey, userId)` pairs from `ActiveSessionRepository` for the target server so in-progress streams are never double-logged before `SessionStateEngine` finalizes them.

---

## 4. System Architecture & Module Boundaries

```text
  Driving Edge (:miru-api)             Core Hexagon (:miru-core)              Driven Edge (:miru-persistence / :miru-app)
  ────────────────────────             ─────────────────────────              ───────────────────────────────────────────
  AdminImportRoutes                    MediaServerAdapter                     :miru-app/adapter/{plex,jellyfin,silo}
   /api/v1/admin/imports/               └─ fetchPlaybackHistory(...) ───────▶   concrete paginated history fetchers
   servers/{serverRef}/* ──▶           CanonicalHistoryImportPort
                                        ├─ Tier 1: external_import_key        :miru-app/importer/server/
  ImportCli                             └─ Tier 2: SemanticDeduplicator         ├─ MediaServerHistoryImporterService
   miru import server ─────▶                                                    ├─ MediaServerHistoryImportJobManager
                                       :miru-core/persistence/repository        └─ ServerHistoryCli
                                        ├─ HistoryReadRepository ───────────▶ :miru-persistence
                                        ├─ LibraryRepository                     ├─ ExposedHistoryReadRepository
                                        └─ PlaybackWriteRepository               ├─ MediaGraphQueries (read-only lookup)
                                                                                 └─ ExposedPlaybackWriteRepository
```

### Package & Module Allocation

| Module | Package / Component | Responsibility & Constraints |
|---|---|---|
| `:miru-core` | `adapter/MediaServerProvider.kt`, `adapter/MediaServerModels.kt`, `adapter/MediaServerAdapter.kt` | Pure `HistoryExportMode` enum on `MediaServerCapabilities`, pure `MediaServerHistoryEntry` / `MediaServerHistoryPage` DTOs, default `probePlaybackHistoryAvailability(): Either<MiruError, Unit> = Unit.right()`, and default unsupported `fetchPlaybackHistory(cursor, pageSize, sinceMs, excludedSectionKeys, allowedExternalUserIds)` on `MediaServerAdapter`. Zero Ktor, Exposed, HTTP, persistence, or importer imports. |
| `:miru-core` | `importer/core/SemanticDeduplicator.kt` (new), `CanonicalImportModels.kt`, `HistoryBatchImportSink.kt` | Pure semantic cross-server matching algorithm (`SemanticPlayWindow`, `SemanticDedupIndex`), `CanonicalImportOptions.deduplicateCrossServer` (default `false` for existing Tautulli/Tracearr callers to preserve backwards compatibility; `true` for native server imports), and granular counters (`playsSkippedExactDuplicate`, `playsSkippedSemanticDuplicate`, `playsSkippedMissingTimestamp`, `playsSkippedExcludedLibrary`, per-user tallies). Zero Exposed/SQL/Ktor imports. |
| `:miru-core` | `persistence/repository/HistoryReadRepository.kt`, `LibraryRepository.kt` | Read-only port methods: (1) load compact `(userId, mediaEntityId, startedAtMs, stoppedAtMs)` rows for a set of `userId`s with optional `minStoppedAtMs` bound, (2) read-only batch lookup of canonical `media_entity_id` from `(serverId, ratingKey)`, external GUIDs, and fallback normalized keys without mutating `media_entities` (preserving `dryRun` purity). |
| `:miru-persistence` | `ExposedHistoryReadRepository.kt`, `MediaGraphQueries.kt` | Dual-DB (SQLite + PostgreSQL) implementations of the read-only dedup index and non-mutating entity-ID lookup using `readDatabase`, verified by shared `RepositoryContractSpec`. |
| `:miru-app` | `adapter/{plex,jellyfin,silo}/*` | Provider-specific `fetchPlaybackHistory(...)` implementations reusing each adapter's hardened HTTP client, `ServerOriginGuard`, rate-limit backoff, and secret redaction. |
| `:miru-app` | `importer/core/MiruCanonicalHistoryImportPort.kt`, `importer/server/MediaServerHistoryImporterService.kt`, `MediaServerHistoryImportJobManager.kt`, `ServerHistoryCli.kt` | Wires `SemanticDedupIndex` into `MiruCanonicalHistoryImportPort`, orchestrates preflight inspection, library metadata hydration, active-session filtering, canonical streaming, single-flight async job tracking (`ImportJobLifecycle`), cooperative cancellation, and `ImportCompleted`/`ImportFailed` webhooks. |
| `:miru-api` | `http/AdminImportRoutes.kt`, `http/ServerDtos.kt`, `openapi.yaml` | Thin driving routes under `/api/v1/admin/imports/servers/{serverRef}/*`, additive `historyExportMode` on `ServerCapabilitiesDto`, and OpenAPI contract updates. |
| `web/` | `ServerHistoryImportPanel.svelte`, `AddServerModal.svelte`, `admin/+page.svelte`, `history/+page.svelte`, `serverHistoryImport.ts` | Guided preflight → dry-run preview (with per-user breakdown) → commit UI inside **Admin → Import**, plus non-blocking contextual handoffs from `AddServerModal` and the `/history` admin empty state. |

---

## 5. Two-Tier Deduplication & Transitive Migration Algorithm

### 5.1 Tier 1 — Exact Idempotency (`external_import_key`)
Every incoming play receives a deterministic server-scoped `external_import_key`:
- Plex native: `"plex-native:<serverId>:<historyKey>"` (falling back to SHA-256 over `(source, serverId, externalUserId, ratingKey, startedAtMs)` if `historyKey` is absent).
- Silo native: `"silo-native:<serverId>:<nativeHistoryId>"` (or SHA-256 fallback).
- Jellyfin stock: `"jellyfin-native:<serverId>:<externalUserId>:<itemId>:<lastPlayedAtMs>"`.

Re-running the same server import skips previously imported rows at Tier 1 in O(1) via the existing `playback_history.external_import_key` unique index (`playsSkippedExactDuplicate`).

### 5.2 Tier 2 — Semantic Cross-Server & Live-Play Deduplication
When `deduplicateCrossServer = true`, any play passing Tier 1 is checked against `SemanticDedupIndex` before writing.

#### Step A: Canonical Viewer Resolution
For each target Miru `userId` encountered during the import:
- If `userId` is linked to an `auth_account_id` in `auth_account_media_users`, its canonical viewer key is `account:<auth_account_id>`, and its viewer scope includes **all** linked `media_user_id`s across every configured server (Plex, Jellyfin, Silo, and offline historical placeholder servers).
- Otherwise, its canonical viewer key is `user:<userId>`, and its viewer scope is `{ userId }` (still deduplicating against Miru live plays and Tautulli/Tracearr imports on the *same* server).

#### Step B: Non-Mutating Canonical Media Resolution (`media_entity_id` & Episode Discriminator)
Resolve the incoming play's canonical media key (`SemanticMediaKey`) using the exact same entity model as `MediaGraphStore.resolveEntitiesForHistoryMedia` (`movie → movie entity`, `episode → show entity`, `track → track entity`):
1. Exact `(server_id, rating_key)` hit in `media_entity_keys` (populated by deep library sync; for `episode` keys pointing to an episode entity, dereference `parent_entity_id` to the show entity so it matches `history_media_dim.media_entity_id`).
2. External provider GUID match (`tmdb://`, `tvdb://`, `imdb://`, `mbid://`) in `media_entity_guids` / `media_entities` (`grandparentProviderGuid` with `media_type = 'show'` for episodes).
3. Normalized fallback canonical key (`buildFallbackCanonicalKey(...)`, using `normalizeShowTitle(grandparentTitle, title)` for episodes).

Because `history_media_dim.media_entity_id` maps every episode of a series to its **show** entity, episodes additionally carry a sub-entity discriminator (`ep:<parentIndex>:<mediaIndex>` when both season and episode numbers are present, falling back to `epTitle:<foldTitleForGraph(title)>`) so consecutive episodes in a binge-watch never collide with each other while still matching across Plex, Jellyfin, and Silo.

If no existing `media_entity_id` matches, the media has never been logged in Miru — it cannot be a cross-server duplicate and proceeds directly to insert (where `HistoryDimensionStore` creates and links the entity atomically). Because lookup is read-only, `dryRun = true` performs zero database writes.

#### Step C: Time-Window Matching Predicate
Let base tolerance $\Delta = 5\text{ minutes}$ (`300_000 ms`), track/short-media tolerance cap $\Delta_{\text{track}} = 30\text{ seconds}$ (`30_000 ms`), and minimum interval span $S_{\min} = 60\text{ seconds}$ (`60_000 ms`).

Classify any play record $P$ (existing $E$ or incoming $I$) as:
- **Interval play** if $P.\text{stoppedAtMs} - P.\text{startedAtMs} \ge S_{\min}$, with span $L(P) = P.\text{stoppedAtMs} - P.\text{startedAtMs}$.
- **Point-in-time play** if $P.\text{stoppedAtMs} - P.\text{startedAtMs} < S_{\min}$, represented by timestamp $t(P) = P.\text{stoppedAtMs}$.

For music tracks (`mediaType == "track"`), cap the effective tolerance to $\Delta_{\text{eff}} = \min(\Delta, \Delta_{\text{track}})$; otherwise $\Delta_{\text{eff}} = \Delta$.

Two plays $I$ and $E$ for the same `(canonicalViewerKey, mediaEntityId)` are considered a **semantic duplicate** if and only if:
1. **Interval vs. Interval:**
   - Let $L_{\min} = \min(L(I), L(E))$ and proportional boundary tolerance $\Delta_b = \min(\Delta_{\text{eff}},\; \max(0,\; \lfloor L_{\min} / 2 \rfloor - 1\text{ ms}))$.
   - Their **unpadded** intervals overlap by at least $\min(60\text{ s},\; 0.25 \cdot L_{\min})$, **OR**
   - $|I.\text{startedAtMs} - E.\text{startedAtMs}| \le \Delta_b$, **OR**
   - $|I.\text{stoppedAtMs} - E.\text{stoppedAtMs}| \le \Delta_b$.
2. **Point vs. Interval** (either $I$ is point and $E$ is interval, or vice versa):
   - If the point play is timestamp-only ($L(\text{point}) = 0$): $t(\text{point}) \in [\text{interval}.\text{startedAtMs} - \Delta_{\text{eff}},\; \text{interval}.\text{stoppedAtMs} + \Delta_{\text{eff}}]$.
   - If the point play has a positive measured span ($L(\text{point}) > 0$): requires positive unpadded overlap or $t(\text{point}) \in [\text{interval}.\text{startedAtMs} - \Delta_b,\; \text{interval}.\text{stoppedAtMs} + \Delta_b]$ with $\Delta_b = \min(\Delta_{\text{eff}},\; \max(0,\; \lfloor \min(L(\text{interval}), L(\text{point})) / 2 \rfloor - 1\text{ ms}))$.
3. **Point vs. Point:**
   - If both have positive spans ($L(I) > 0$ and $L(E) > 0$): applies the same unpadded overlap ($0.25 \cdot L_{\min}$) or proportionally capped boundary tolerance $\Delta_b$ as Interval vs. Interval so back-to-back short interludes (e.g., 25-second tracks) stay distinct.
   - Otherwise (timestamp-only point play): $|t(I) - t(E)| \le \Delta_{\text{eff}}$.

**Why unpadded overlap + proportionally capped boundary proximity (not fixed endpoint padding)?**  
Padding both endpoints by $\pm 5\text{ min}$ causes back-to-back rewatches of a 22-minute episode to falsely overlap, and using an uncapped $5\text{ min}$ boundary tolerance causes back-to-back replays of songs ($2\text{–}4\text{ min}$) or short episodes ($5\text{ min}$) to match on $|start_A - start_B| \le 5\text{ min}$. Bounding $\Delta_b$ below $L_{\min} / 2$ (and capping tracks to $30\text{ s}$) guarantees back-to-back replays of any duration remain distinct while preserving clock-skew, resume-merge, and Plex `viewedAt` (~90% scrobble threshold) tolerance for full-length movies and episodes.

### 5.3 Walkthrough of Key Scenarios

| Scenario | Existing Row in Miru ($E$) | Incoming Row ($I$) | Outcome |
|---|---|---|---|
| **Silo `admin_playback_history` after Miru live Silo tracking** | Live Miru Silo play `20:00–22:00` (no `external_import_key`) | Silo `GET /api/v2/admin/playback-history` `20:00–22:00` (`session_id = sess-1`) | 100% overlap / matching boundaries → **Skipped** (keeps live play; pre-Miru Silo plays import with full telemetry) |
| **Plex → Miru + Plex → Silo + Silo → Miru** | Plex `20:00–22:00` (Tautulli/live/native) | Silo `admin_playback_history` contains only native Silo streams (and any overlapping cross-server watch is caught by Tier 2) | **Zero duplicates** — Plex history stays under Plex; Silo streams import cleanly under Silo |
| **Silo imported from an *unconnected* old Plex server** | *(none in Miru)* | Silo `admin_playback_history` does not include Plex-imported `userstore` rows (if Silo ever exposes them later, semantic dedup preserves them when absent in Miru) | Silo UI advises importing old Plex history directly from Plex / Tautulli / Tracearr |
| **Live Miru play on Plex → later Plex native import** | Live Miru `20:00–22:00` (no `external_import_key`) | Plex native `viewedAt = 21:57` (90% threshold) | `|21:57 - 22:00| = 3m ≤ 5m` → **Skipped** (keeps live telemetry) |
| **Back-to-back rewatch of a 22m episode** | Watch 1: `20:00–20:22` | Watch 2: `20:23–20:45` (or point `20:45`) | Unpadded overlap `0`, start/stop deltas `23m > 5m`, `20:45 ∉ [19:55, 20:27]` → **Imported** |
| **User watched on Silo *after* migrating from Plex** | Plex history ends in 2026-10 | Silo native play in 2026-11 | Disjoint timestamps → **Imported** |
| **Jellyfin live / Tracearr → Miru + Jellyfin stock import** | Jellyfin `20:00–22:00` (live or Tracearr, full telemetry) | Jellyfin `UserData.LastPlayedDate = 22:00` | Matches `stoppedAtMs` within ±5m → **Skipped** (keeps rich live/Tracearr row; pre-Miru items import) |
| **Jellyfin → Silo → Miru + Jellyfin stock import** | Jellyfin stock `LastPlayedDate = 22:00` (or Silo imported from Jellyfin at `22:00`) | Matching `22:00` entry from the other server | Matches on canonical `ProviderIds` + `stoppedAtMs` → **Skipped** in either order |

### 5.4 Bounded-Memory Execution & Intra-Import Deduplication
- Before streaming plays for a target server, Miru executes a single read-only query against `readDatabase` (`playback_history JOIN history_media_dim`) fetching `(user_id, media_entity_id, started_at_ms, stopped_at_ms)` for all `viewerUserIds` in scope (optionally bounded by `stopped_at_ms >= sinceMs - Δ`).
- Records are indexed in memory by `(canonicalViewerKey, mediaEntityId)` using compact primitive `LongArray` pairs (`16 bytes` per play ≈ `1.6 MiB` per `100,000` plays).
- Lookup is O(log N) binary search per play (typically `< 10` entries per `(viewer, media)` pair) — **zero per-row DB queries** and identical behavior between `dryRun = true` and real writes.
- Every newly accepted play is appended to the in-memory index so overlapping duplicate entries within the same upstream export are caught cleanly, while the proportional boundary cap and 30-second track cap ensure back-to-back song repeats and short episodes are never collapsed even on an empty database.

---

## 6. UI/UX Design Decisions (Operate Mode · `DESIGN.md`)

### 6.1 Surface Mode, Visual Authority & Binding Constraints
- **Mode:** **Operate** — the admin is completing a deliberate, potentially high-volume data chore. Clarity, earned familiarity, scanability, and restraint lead; zero decorative motion, zero marketing copy, zero invented controls.
- **Visual Authority (`DESIGN.md` — "The Watchful Tabby"):**
  - **Flat-at-Rest & No Nested Bordered Cards:** `<ServerHistoryImportPanel />` uses the exact outer container of `TautulliImportPanel.svelte` and `TracearrImportPanel.svelte` (`rounded-xl border border-border bg-surface`), separated internally by hairline `divide-y divide-border` dividers and `rounded-lg bg-elevated/55` raised rows (never bordered cards inside cards).
  - **Concentric Corners:** `12px` (`rounded-xl`) outer panel, `8px` (`rounded-lg`) inset rows and inputs, `6px` (`rounded-md`) tags/segments.
  - **Status Is Sacred & Ink, Not Fill:** Never use stream-decision tokens (`direct-play`, `direct-stream`, `hw-transcode`, `sw-transcode`) or orange/pine fill values for text. Use semantic `success`, `warning`, `danger`, `accent`, and `neutral` tones paired with text labels.
  - **The Glow Means Live:** Zero orange glow or breathing animations anywhere in import flows.
  - **Twelve-Pixel Floor & Mono Is for Numbers:** All interface copy ≥ `12px` (`text-xs`); every count, duration, timestamp, and progress metric uses `font-mono tabular-nums`.
  - **One Primary per Group:** Strictly one `Button variant="primary"` per action bar; secondary actions use `outline` or `ghost`.
  - **WCAG 2.2 AA & Mobile Parity (`375px`+):** Full keyboard navigation, `aria-live="polite"` progress announcements, `motion-reduce:` fallbacks via `$lib/motion.ts`, `44px` mobile tap targets, and zero horizontal page overflow. Reuse `$components/ui` (`SegmentedControl`, `Select`, `DatePicker`, `Switch`, `Checkbox`, `Button`, `StatusBadge`, `Tag`, `Skeleton`, `EmptyState`) exclusively.

### 6.2 Entry Points & Contextual Onboarding (Context Over Ceremony)
Rather than bolting a mandatory 5th step onto `AddServerModal.svelte` (which already covers Authorize → Server → Libraries → Connected), expose **one canonical workspace** with **two quiet, optional onboarding handoffs**:

1. **Primary Workspace — Admin → Import (`web/src/routes/admin/+page.svelte`):**
   - Extend `IMPORT_SOURCE_OPTIONS` in `SegmentedControl` to three peer tabs: **`Media Server` | `Tautulli` | `Tracearr`**.
   - Deep-linkable via URL query params (`/admin?section=import&source=server&server=<slug>`), so onboarding handoffs land directly on the newly connected server pre-selected.
   - Default to `Media Server` when at least one configured server supports history export (and no `?source=` query param is specified), preserving direct access to Tautulli and Tracearr in one click.
2. **Post-Connect Handoff — `AddServerModal.svelte` (`done` step):**
   - Keep **`Done`** as the primary footer button so connecting a server never feels trapped or longer.
   - For **new** (non-reconnect) servers where `historyExportMode !== 'NONE'`, render a quiet secondary `Button variant="outline" size="sm"` **`Import Watch History`** alongside `Done` (navigates to `/admin?section=import&source=server&server=<slug>`).
   - Add one context-aware sentence under the confirmation summary:
     - *First server (`existingServers.length === 0`):* *"Live monitoring is active. You can backfill past plays from `<ServerName>` now or anytime under Admin → Import."*
     - *Additional server (`existingServers.length >= 1`):* *"Migrating from an older server? Import that server first and link users in People before importing `<ServerName>`."*
3. **Empty-State Handoff — `/history` (`ADMIN` role only):**
   - When an admin opens `/history` with `0` plays and at least one export-capable server connected, replace the passive empty message with an actionable first-use `EmptyState`: explains that live plays appear as streams finish and offers a single **`Import Past History`** CTA to `/admin?section=import&source=server`. Viewers (`USER` role) never see admin import CTAs.

### 6.3 Layout & Progressive Disclosure (`ServerHistoryImportPanel.svelte`)

```text
┌────────────────────────────────────────────────────────────────────────────┐
│ Import from Media Server                                                   │
│ Backfill watch history directly from a connected Plex, Silo, or Jellyfin   │
│ server. Duplicate plays already in Miru are skipped automatically.         │
├────────────────────────────────────────────────────────────────────────────┤
│ Server  [ (Plex) Main Plex ▾ ]                           [Refresh Check]   │
│ Tip (contextual, 1 line): Use Tautulli/Tracearr? Import there first for    │
│ full codec & transcode data.                                               │
├────────────────────────────────────────────────────────────────────────────┤
│ Pre-flight Readiness (raised rows, Skeleton while loading)                 │
│  ┌──────────────────────────────────────────────────────────────────────┐  │
│  │ [Per-play log]  Plex history imports dated plays; codecs & transcode │  │
│  │                 causes are not stored by Plex.                       │  │
│  └──────────────────────────────────────────────────────────────────────┘  │
│  ┌──────────────────────────────────────────────────────────────────────┐  │
│  │ [Warning] Libraries not synced yet · Cross-server     [Run Deep Sync]│  │
│  │           matching works best after external IDs sync.               │  │
│  └──────────────────────────────────────────────────────────────────────┘  │
│  ┌──────────────────────────────────────────────────────────────────────┐  │
│  │ [Warning] 2 users not linked across servers (alex,    [Open People →]│  │
│  │           kids) · Silo sub-profiles need manual link.                │  │
│  └──────────────────────────────────────────────────────────────────────┘  │
├────────────────────────────────────────────────────────────────────────────┤
│ ▸ Import options (date filter, user scope, cross-server dedup)             │
├────────────────────────────────────────────────────────────────────────────┤
│ Active streams & 1 excluded library skipped. [Preview Dry Run] [Import]    │
├────────────────────────────────────────────────────────────────────────────┤
│ [Dry-run preview]  Main Plex · 1,420 read                                  │
│  Plays Read  Would Import  Already Imported  Matched Existing  Malformed   │
│    1,420         310              0                1,110           0       │
│  Per-user breakdown (highlights Unlinked users before committing)          │
│  User                Would Import   Exact Dupes   Matched Existing         │
│  alice (linked)               120             0              1,110         │
│  kids [Unlinked]              190             0                  0         │
├────────────────────────────────────────────────────────────────────────────┤
│ ▸ CLI import for large histories                                           │
└────────────────────────────────────────────────────────────────────────────┘
```

#### Key Interaction Rules
1. **Pre-flight Readiness Strip (Auto-loaded, Actionable Inline):**
   - Loads automatically when a server is selected (`<Skeleton>` placeholder rows matching final height — never a blocking spinner).
   - **Fidelity row:** Uses `Tag` (`Per-play log`) for Plex (*"Imports dated plays from Plex history; codecs & transcode causes are not recorded by Plex"*) and Silo (*"Imports plays streamed on Silo with full codec & transcode telemetry. History imported into Silo from Plex or Jellyfin stays in Silo's profile store and should be imported directly from the original server."*), and `StatusBadge tone="warning"` (`Latest play only`) for Jellyfin stock `UserData` with plain-language disclosure (*"Stock Jellyfin only keeps each item's most recent play date. Earlier rewatches and items marked watched without a date are skipped."*).
   - **Library sync row:** If `deepSynced == true`, shows a quiet single-line `StatusBadge tone="success"` (`Libraries synced` · `<N> items`). If `deepSynced == false`, shows a `bg-warning-soft/75` raised row with an inline **`Run Deep Sync`** (`Button variant="outline" size="sm"`) button that invokes `POST /api/v1/libraries/sync?deep=true&serverId=...` and refreshes preflight automatically on completion — no tab switching required.
   - **User-linking row (multi-server only):** Hidden when Miru has only 1 server (zero noise on single-server installs!). When `configuredAndHistoricalServerCount > 1` and `unlinkedUsers.length > 0`, displays a `bg-warning-soft/75` raised row listing up to 5 unlinked usernames (with expandable overflow), explicitly calling out Silo sub-profiles when applicable (*"Silo sub-profiles don't carry an email address for automatic linking"*), and a direct link **`Open People`** → `/users`.
   - **Contextual ordering tip:** Shown only when relevant — (a) Plex server with zero prior Tautulli/Tracearr imports gets a quiet 1-line link to switch to Tautulli/Tracearr for fuller telemetry; (b) multi-server installs show a 1-line migration order reminder (*"Migrating servers? Import your older server first, then link users in People."*).
2. **Collapsible Import Options (`miru-collapse`, closed by default):**
   - **Only import plays on or after (UTC):** `$components/ui/DatePicker` + `Clear` button (matching `TracearrImportPanel.svelte`).
   - **Users filter:** Default `All users`; optional checkboxes to scope an import to specific users (useful for testing or migrating one household member at a time).
   - **Cross-server & live deduplication:** `$components/ui/Switch` (**On** by default) with concise helper copy: *"Skip plays matching an existing Miru play for the same linked user and title within 5 minutes."*
3. **Action Bar & Dry-Run First Clarity:**
   - **Idle:** `Button variant="outline"` **`Preview Dry Run`** + `Button variant="primary"` **`Import History`**.
   - **Zero-change dry run:** When a dry-run preview returns `playsImported == 0`, display a calm confirmation (*"All `<N>` plays from `<ServerName>` are already in Miru — nothing new to import."*) and disable `Import History` until options/server change, avoiding wasted no-op jobs.
   - **Running:** Swap action buttons for `Button variant="outline"` **`Cancel Import`**; disable server select and options while running.
4. **Honest Progress Indication:**
   - Use determinate `role="progressbar"` (`aria-valuenow` / `aria-valuemax`) whenever the upstream API reports a total record count (Plex `X-Plex-Container-TotalSize`, Jellyfin `TotalRecordCount`); use `animate-indeterminate` (with `motion-reduce:` static bar) only for cursor-only streams without a total count (Silo). Never fabricate percentage progress.
   - Announce phase transitions and live `font-mono tabular-nums` counts (`read`, `imported`, `duplicates`) in an `aria-live="polite"` region, plus rate-limit wait disclosure whenever `rateLimitWaitMs > 0`.
5. **Report With Per-User Breakdown (The Unlinked-User Safety Net):**
   - Separate **Already Imported** (Tier 1 exact key) from **Matched Existing** (Tier 2 semantic live/cross-server match) in the KPI strip so admins can directly verify that cross-server deduplication worked. Include **No Play Date** when `> 0` (or on Jellyfin).
   - Render a **per-user breakdown table** (`User`, `Would Import / Imported`, `Exact Dupes`, `Matched Existing`, `Skipped`; stacked cleanly on `375px` mobile), tagging any unlinked user on a multi-server setup with a neutral `Tag` (`Unlinked`). If an admin forgot to link one household member before dry-running Silo, that row stands out immediately (`Unlinked` + `0` matched existing + hundreds of `Would Import`) before any rows are committed.
   - On non-dry-run completion with `playsImported > 0`, invalidate `routeCache` / query prefixes (`history`, `stats`, `users`, `libraries`, `wrapped`, `highlights`) and offer a quiet **`View History`** link (`/history?server=<slug>`).

### 6.4 Complete UI State & Actionable Error Matrix

| State | Visual Treatment & UX Copy (per `clarify.md`) |
|---|---|
| **No eligible servers** | `EmptyState` explaining no connected server supports history export (or all servers are disconnected), with CTA **`Manage Servers`** → `/admin?section=servers`. |
| **Preflight loading** | `<Skeleton>` rows matching preflight strip height; action buttons disabled until preflight settles. |
| **Preflight error (403 Silo scope)** | `bg-danger-soft` alert: *"Silo denied access to watch history. Your API key may lack history read permission — update the key in Silo and reconnect this server."* + **`Retry`** button. |
| **Preflight error (unreachable)** | `bg-danger-soft` alert: *"Could not reach `<ServerName>`. Verify the server is online in Admin → Servers, then try again."* + **`Retry`** button. |
| **Conflict (409 concurrent job)** | `bg-warning-soft/75` alert: *"Another history import is already running. Wait for it to finish or cancel it before starting a new one."* |
| **Standby replica (503 `leaderOnly`)** | `bg-warning-soft/75` alert: *"History imports run on the active Miru leader node. Retry in a moment."* |
| **Cancelled mid-run** | Neutral status notice stating how many plays were committed before cancellation (if non-dry-run) and reassuring the admin: *"Safe to re-run — committed plays will be skipped automatically."* |

---

## 7. HTTP API, CLI & Operational Controls

### 7.1 HTTP Endpoints (`AdminImportRoutes.kt`)
Mounted under `/api/v1/admin/imports/servers/{serverRef}` (`serverRef` accepts UUID or persistent slug via `ServerRefResolver`):

| Method & Path | Auth & Guards | Purpose |
|---|---|---|
| `GET /api/v1/admin/imports/servers/{serverRef}/preflight` | `requireAdmin` | Returns `historyExportMode`, fidelity notices, library sync readiness (`deepSynced`, `cachedItemCount`), `excludedSectionCount`, `multiServerContext`, `unlinkedUsers` (id, username, displayName, serverType), and recommended ordering hints. Fails closed with `409 Conflict` if `historyExportMode == NONE` or the server is disconnected. |
| `POST /api/v1/admin/imports/servers/{serverRef}/jobs` | `requireAdmin`, `leaderOnly`, `AdminProbeRateLimiter` | Starts an async import job (`dryRun`, optional `sinceMs`, optional `userIds`, `deduplicateCrossServer = true`). Concurrency cap `maxConcurrentJobs = 1` (`409 Conflict` if running). Returns `202 Accepted`. |
| `GET /api/v1/admin/imports/servers/{serverRef}/jobs/{jobId}` | `requireAdmin`, `leaderOnly` | Polls job status, phase (`PREFLIGHT` → `HYDRATING_MEDIA` → `BUILDING_DEDUP_INDEX` → `IMPORTING_HISTORY` → `DONE`), live counters (including optional `totalEstimated` for determinate progress), and final report (including `users[]` per-user breakdown). |
| `DELETE /api/v1/admin/imports/servers/{serverRef}/jobs/{jobId}` | `requireAdmin`, `leaderOnly` | Cooperatively cancels a running job or evicts a completed job snapshot (`204 No Content`). |

### 7.2 CLI Parity (`ImportCli.kt`)
```bash
miru import server \
  --server <slug-or-uuid> \
  [--since 2025-01-01T00:00:00Z] \
  [--user <externalUserId>] \
  [--dry-run] \
  [--no-cross-server-dedup]
```

### 7.3 Security, Webhooks & Resource Bounds
- **No new credentials or outbound surfaces:** Reuses the target server's existing `ServerInstanceRuntime` adapter (`ServerOriginGuard`, SSRF validation, `Redirect.NEVER`, rate-limit backoff, secret redaction).
- **Write priority:** Batch writes run inside `withBackgroundWritePriority { ... }` so SQLite live stream tracking always preempts background import batches.
- **Webhooks:** Emits existing `WebhookEvent.ImportCompleted` / `WebhookEvent.ImportFailed` with `source = "<serverType>-native"` (e.g., `"plex-native"`, `"silo-native"`, `"jellyfin-native"`).

---

## 8. Persistence & Konsist Invariants

### Persistence & Dual-DB Parity
- **Zero schema migrations in Phase 1.** All required data already exists in `playback_history`, `history_media_dim`, `media_entities`, `media_entity_guids`, `media_entity_keys`, `media_items_cache`, `server_excluded_libraries`, and `auth_account_media_users`.
- The new read-only query loading existing `(user_id, media_entity_id, started_at_ms, stopped_at_ms)` for a viewer's linked `user_id`s executes on `readDatabase` using existing `playback_history` user/time indexes joined to `history_media_dim(id)` and must have 1:1 SQLite + PostgreSQL coverage in `RepositoryContractSpec`.
- Existing CQRS read/write separation holds: `SemanticDedupIndex` reads via `HistoryReadRepository` (read pool) while `HistoryBatchImportSink` writes via `PlaybackWriteRepository` (write pool).

### Konsist Boundary Invariants (`ArchitectureBoundaryTest.kt`)
1. `adapter` root contracts (`MediaServerAdapter`, `MediaServerCapabilities`, `MediaServerModels`) must remain completely free of `importer..`, `persistence..`, `http..`, `io.ktor`, and concrete provider imports.
2. Concrete provider adapters (`adapter.plex..`, `adapter.jellyfin..`, `adapter.silo..`) must never import `importer..`, `persistence.table..`, `persistence.repository..`, or sibling adapters. (Expand the existing `adapter.plex.. and adapter.jellyfin..` Konsist test to include `adapter.silo..` as well.)
3. `importer.core..` (`SemanticDeduplicator`, `CanonicalHistoryImportPort`, `HistoryBatchImportSink`) must remain free of Ktor, Exposed, SQL, HTTP, and concrete adapter imports.
4. `importer.server..` (`MediaServerHistoryImporterService`, `MediaServerHistoryImportJobManager`, `ServerHistoryCli`) must remain provider-agnostic and free of concrete provider adapter imports (`adapter.plex..`, `adapter.jellyfin..`, `adapter.silo..`) and sibling importers (`importer` / `importer.tracearr..`).

---

## 9. Consequences & Revisit Triggers

### Consequences
- **Solves Priority 1 & Priority 2 in one cohesive architecture:** New users without Tautulli/Tracearr can backfill history directly from Plex, Silo, or Jellyfin, while multi-server and migrating users get deterministic cross-server deduplication without losing history from unconnected upstream servers.
- **Zero schema churn:** Reuses Miru's Canonical Media Graph, `auth_account_media_users`, and `CanonicalHistoryImportPort` without adding tables or breaking rolling-update compatibility.
- **Honest fidelity boundaries & safe UX:** Never fabricates timestamps for unwatched/timestamp-less items, never downgrades rich telemetry with sparse history, respects excluded libraries, and surfaces unlinked users and duplicate counts before committing.

### When to Revisit This Decision
1. **Jellyfin Playback Reporting plugin (API & backup upload):** If users request multi-play historical logs from Jellyfin beyond stock `LastPlayedDate`, add optional plugin detection in `JellyfinMediaServerAdapter` that upgrades `historyExportMode` to `PER_PLAY_LOG` dynamically (supplementing pre-plugin items from stock `UserData.LastPlayedDate` via the same semantic dedup), and/or add an offline `.tsv`/SQLite upload importer for decommissioned Jellyfin servers.
2. **Post-hoc duplicate reconciliation tool:** Specified in [ADR-005](adr-005-sparse-play-upgrade-and-duplicate-reconciliation.md) (`MRU-286`, `MRU-288`, `MRU-289`) — adds an Admin → Import **`Deduplicate`** tab and `miru import reconcile` CLI using pairwise clique clustering via `SemanticDeduplicator`, per-pair exclusion, and atomic rollup subtraction.
3. **Sparse-to-rich play upgrade:** Specified in [ADR-005](adr-005-sparse-play-upgrade-and-duplicate-reconciliation.md) (`MRU-286`, `MRU-287`, `MRU-289`) — upgrades same-server `plex-native:` / `jellyfin-native:` rows in place when Tautulli or Tracearr is imported later, backed by atomic `StatsRollupDeltaBatch` updates.
4. **Origin `machine_id` provenance hint:** If Silo (or future media servers) expose the exact origin server `machine_id` on imported plays, Miru can optionally cross-check `origin_machine_id` against `media_servers.machine_id` as an additional confidence signal — *only* when that specific `machine_id` is present in Miru.
