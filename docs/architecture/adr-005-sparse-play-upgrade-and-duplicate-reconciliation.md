# ADR-005: Sparse-to-Rich Play Upgrade & Post-Hoc Duplicate Reconciliation

> **Status:** Proposed  
> **Date:** 2026-12-21  
> **Scope:** `miru-core` (`importer/core/`, `persistence/model/`, `persistence/repository/`), `miru-persistence` (`ExposedPlaybackWriteRepository`, `ExposedHistoryReadRepository`, `StatsRollupSupport`), `miru-api` (`AdminImportRoutes`, `importer/`, `openapi.yaml`), `miru-app` (`importer/core/`, `importer/`, `importer/tracearr/`, `importer/reconcile/`, `ImportCli`), `web/` (`Admin → Import`, `TautulliImportPanel`, `TracearrImportPanel`, `DuplicateReconciliationPanel`)  
> **Related Work:** `MRU-286` (shared `PlayRichness`, `DuplicateClusterer` & atomic rollup batch ops), `MRU-287` (sparse-to-rich play upgrade for Tautulli & Tracearr), `MRU-288` (post-hoc duplicate reconciliation service, HTTP API & CLI), `MRU-289` (Admin → Import Deduplicate tab & sparse-play upgrade UI), [`docs/architecture/adr-004-native-history-import-and-cross-server-dedup.md`](adr-004-native-history-import-and-cross-server-dedup.md), [`docs/architecture/adr-001-atomic-write-through-rollups.md`](adr-001-atomic-write-through-rollups.md), [`DESIGN.md`](../../DESIGN.md)

---

## 1. Decision

1. **Zero schema migrations.** Both sparse-to-rich play upgrades and post-hoc duplicate reconciliation build strictly on existing `playback_history`, content-addressed dimension tables (`history_device_dim`, `history_stream_profile_dim`, `history_media_dim`), `auth_account_media_users`, and Miru's nine write-through stats rollup tables.
2. **Share one pure `PlayRichness` evaluator (`:miru-core`) and two atomic write-through rollup batch primitives (`:miru-persistence`):**
   - `PlaybackWriteRepository.upgradeSparseBatch(...)` backed by batched `applyRollupBatchMerge(...)`.
   - `PlaybackWriteRepository.deleteDuplicatesBatch(...)` backed by `applyRollupDeleteForRecords(...)` with in-transaction keeper existence verification.
   - Both execute inside `withBackgroundWritePriority`, acquire `FOR UPDATE` on `stats_rollup_state` (PostgreSQL), respect active chunked rebuild cursors, and ship with 1:1 SQLite + PostgreSQL parity in `RepositoryContractSpec`.
3. **Sparse-to-Rich Play Upgrade (Ingest-Time Enrichment):**
   - **Same-server only** (`existing.serverId == incoming.serverId && existing.userId == incoming.userId`). Cross-server overlaps are never rewritten across servers.
   - **ON by default** on rich canonical importers (Tautulli, Tracearr) whenever sparse native plays exist on the target server, with an explicit opt-out toggle (`upgradeSparsePlays = true`, CLI `--no-upgrade-sparse`).
   - **Targets sparse native imports only** (`external_import_key` prefixed `plex-native:` or `jellyfin-native:`), requires an unambiguous 1-to-1 match via `SemanticDeduplicator`, and **replaces `external_import_key`** with the richer source's key (`tautulli:<serverId>:<refId>` / `tracearr:<serverId>:<chainId>`) so re-imports are O(1) Tier-1 idempotent while native re-imports still skip at Tier 2.
4. **Post-Hoc Duplicate Reconciliation (Admin Maintenance + CLI):**
   - Lives as a 4th peer tab (**`Deduplicate`**) inside **Admin → Import** (`Media Server | Tautulli | Tracearr | Deduplicate`), plus CLI `miru import reconcile`.
   - Scans **cross-server duplicates by default** (distinct `server_id` under linked `auth_account_media_users`), with an optional **`Include same-server overlaps`** toggle (e.g., live Miru + historical import).
   - Uses **pairwise clique clustering** via `SemanticDeduplicator` (flagging non-clique chains as `ambiguousClusters` and never auto-deleting them), selects a deterministic keeper via `PlayRichness` + optional `preferredServerId`, supports **per-pair exclusion** (`excludedClusterIds`) in preview/apply, enforces a strict **two-phase Preview → Explicit Apply** workflow, and emits a **structured JSON audit log only** (no outbound webhook).

---

## 2. Shared Core Primitives

### 2.1 Provenance & Telemetry Richness (`PlayRichness.kt` in `:miru-core/importer/core/`)

Pure, framework-free classifier operating on either a full `PlaybackHistoryRecord` or a compact read-only DB projection:

```kotlin
enum class PlayProvenanceTier(val rank: Int) {
    SPARSE_NATIVE(0), // external_import_key starts with "plex-native:" or "jellyfin-native:"
    RICH_IMPORT(1),   // "tautulli:", "tracearr:", "silo-native:", or any other non-sparse import key
    LIVE_MIRU(2),     // external_import_key == null
}
```

**Sparse native prefix rule:**
- `isSparseNativeImportKey(key: String?): Boolean` returns `true` iff `key != null && (key.startsWith("plex-native:") || key.startsWith("jellyfin-native:"))`.

**Structural telemetry richness score (`0..10` deterministic points):**
| Signal | Weight | Rationale |
|---|---|---|
| `videoCodec != null || audioCodec != null` | `+2` | Core stream media telemetry absent from Plex/Jellyfin native logs |
| `videoDecision != null || audioDecision != null` (or non-default `streamDecision != "direct_play"`) | `+2` | Genuine server-reported play decision vs fallback `"direct_play"` |
| `primaryTranscodeCause != null || container != null || bandwidthKbps != null` | `+1` | Enriched transcode/container/bitrate telemetry |
| `playerProduct != null || playerName != null` | `+1` | Resolved client/player identity |
| `playerPlatform != null || ipAddress != null` | `+1` | Platform or network origin |
| Measured interval (`stoppedAtMs - startedAtMs >= 60_000L && watchedDurationSec > 0`) | `+2` | Distinguishes real interval plays from point-in-time (`duration = 0`) records |
| `pausedDurationSec > 0 || viewOffsetMs > 0` | `+1` | Measured pause/resume progress |

**Upgrade eligibility check (`canUpgrade(existing, incoming)`):**
- `existing.serverId == incoming.serverId && existing.userId == incoming.userId`
- `isSparseNativeImportKey(existing.externalImportKey)` is `true`
- `incoming.provenanceTier.rank > PlayProvenanceTier.SPARSE_NATIVE.rank` (and `incoming.richnessScore >= existing.richnessScore`) — guarantees an upgrade never downgrades telemetry.

**Reconciliation keeper comparator (`PlayKeeperComparator`):**
1. Higher `PlayProvenanceTier.rank` (`LIVE_MIRU` > `RICH_IMPORT` > `SPARSE_NATIVE`).
2. Higher structural `richnessScore`.
3. Optional admin-specified `preferredServerId` match (`1` vs `0`).
4. Connected (non-placeholder, `hasEncryptedToken`) server over offline placeholder server.
5. Older server (`server.createdAtMs ASC`), then earlier `startedAtMs ASC`, then `id ASC` (100% deterministic).

### 2.2 Atomic Write-Through Rollup Batch Operations (`:miru-persistence`)

Both operations extend `PlaybackWriteRepository` and `StatsRollupSupport`, keeping all 9 rollup tables and `stats_rollup_state` 100% consistent with `isStatsRollupStateInSync()`:

1. **`upgradeSparseBatch(upgrades: List<PlaybackHistoryUpgrade>): Either<MiruError.PersistenceError, Int>`**
   - Each `PlaybackHistoryUpgrade(targetId, upgradedRecord)` targets one existing `playback_history.id`.
   - Inside a single write transaction (`database.exposedQuery("playback_history_upgrade_sparse_batch")`):
     1. Loads existing rows (`playbackHistoryWithDimensions()` + `deviceDimId`, `streamProfileDimId`, `mediaDimId`, `HistoryMediaDimTable.mediaEntityId`) for all `targetId`s in chunks of `500`.
     2. Re-verifies inside the write transaction that each target row still exists, still matches `(serverId, userId)`, and still has `isSparseNativeImportKey(existing.externalImportKey)` (guards against concurrent races).
     3. Re-checks `external_import_key` uniqueness for the incoming richer keys so a race cannot trigger a unique-constraint failure.
     4. Resolves new `deviceDimId`, `streamProfileDimId`, and (only when `existing.media.durationMs == 0L && incoming.media.durationMs > 0L`, or missing `librarySectionKey`/`providerGuid`) `mediaDimId` in one batched `dimensionStore.resolveForRecords(...)` call.
     5. Updates each row's columns in `playback_history`:
        - `external_import_key` ← incoming richer key
        - `view_offset_ms`, `watched_duration_sec`, `paused_duration_sec`, `completion_percent`, `is_watched`
        - `bandwidth_kbps`, `ip_address`, `location`
        - `device_dim_id`, `stream_profile_dim_id` (and `media_dim_id` if hydrated)
        - `started_at_ms`, `stopped_at_ms`
        - Preserves `id`, `server_id`, `user_id`, `rating_key` (unless upgraded with `media_dim_id`), `live_session_key`.
     6. Emits `sign = -1` (old row + old dims) and `sign = +1` (upgraded row + new dims) into a single `StatsRollupDeltaBatch`, applies deltas in strict PK order, and updates `stats_rollup_state` (`history_sum_watched_sec`, `history_sum_completion_bp`, `history_max_stopped_at_ms`, and chunked rebuild cursor state if a rebuild is active).
     7. Commits pending dimension caches via `runAfterTransactionCommit`.

2. **`deleteDuplicatesBatch(removals: List<DuplicateRemovalSpec>): Either<MiruError.PersistenceError, Int>`**
   - Each `DuplicateRemovalSpec(loserId: String, keeperId: String)` pairs the row to delete with its surviving keeper.
   - Inside a single write transaction (`database.exposedQuery("playback_history_delete_duplicates_batch")`):
     1. Verifies every referenced `keeperId` still exists in `playback_history` (fail-safe: if a keeper was deleted concurrently, skip removing its paired `loserId` so both plays are never deleted).
     2. Loads full joined rows (`playbackHistoryWithDimensions()`) for the verified `loserId`s in chunks of `500`.
     3. Deletes those `loserId`s from `playback_history`.
     4. Calls `applyRollupDeleteForRecords(...)`:
        - Acquires `loadStatsRollupStateForWrite()` (`FOR UPDATE` on PostgreSQL).
        - Respects active chunked rebuild cursor (`isCoveredByRebuildCursor`).
        - Emits `sign = -1` for every deleted row into `StatsRollupDeltaBatch` (`applyToDatabase()` deletes any rollup row whose `play_count <= 0`).
        - Decrements `stats_rollup_state.history_row_count`, `history_sum_watched_sec`, `history_sum_completion_bp`, and recomputes `MAX(stopped_at_ms)` if any deleted row matched `history_max_stopped_at_ms` (or sets `null` when `history_row_count == 0`).

---

## 3. Sparse-to-Rich Play Upgrade (Ingest-Time)

### 3.1 Pipeline Integration (`MiruCanonicalHistoryImportPort` & `HistoryBatchImportSink`)

Extend `CanonicalImportOptions`:
```kotlin
val upgradeSparsePlays: Boolean = false // set true by default in Tautulli/Tracearr
```
Extend `CanonicalImportResult`, `BatchFlushDelta`, `SinkUserTallies`, and `CanonicalImportUserSummary` with `playsUpgraded: Int = 0`.

**Zero-cost fast path when no sparse plays exist:**
- At import session start, when `options.upgradeSparsePlays == true` and `historyReadRepository != null`, query `historyReadRepository.listSparseNativeUpgradeCandidates(serverId, minStoppedAtMs)` — a single indexed read query filtering `server_id = ? AND (external_import_key LIKE 'plex-native:%' OR external_import_key LIKE 'jellyfin-native:%')`.
- If the result is empty (`0` sparse rows on this server), skip building the upgrade index completely — zero memory overhead and zero latency impact for users who never ran native import first.

**When sparse candidates exist (`SessionSparsePlayUpgrader`):**
1. Indexes candidates in a compact `SemanticUpgradeIndex` keyed by `(userId, SemanticMediaKey)` (same `SemanticDeduplicator` window logic, `±5 min` tolerance, storing `(startedAtMs, stoppedAtMs, playId, richnessScore)`).
2. Inside `HistoryBatchImportSink.flushWithPrecheck(...)`, for each record passing Tier 1 (`external_import_key` not already in DB):
   - Check `SessionSparsePlayUpgrader.findUnambiguousUpgradeTarget(record)`:
     - Resolves existing `media_entity_id` in batch via `historyReadRepository.resolveExistingMediaEntityIds(...)`.
     - Finds all unclaimed sparse candidates in `(record.userId, mediaKeys)` matching `SemanticDeduplicator.isMatch(...)` where `incoming.richnessScore >= existing.richnessScore`.
     - **0 matches** → proceeds normally (Tier 2 cross-server dedup if enabled, then insert).
     - **1 match** → marks `target.id` as claimed in `claimedTargetIds`, routes record to `toUpgrade` list instead of `toInsert`.
     - **≥2 matches (ambiguous)** → leaves sparse rows untouched and logs a bounded warning (prevents corrupting back-to-back rewatches when timestamps are coarse).
   - On `dryRun = true`: increments `playsUpgraded` (and per-user `playsUpgraded`) without writing.
   - On `dryRun = false`: commits `toUpgrade` via `withBackgroundWritePriority { playbackHistoryRepository.upgradeSparseBatch(toUpgrade) }` and `toInsert` via `insertBatchIfAbsentByImportKey(toInsert)`.
   - Post-import invalidation triggers whenever `historySink.importedCount > 0 || historySink.upgradedCount > 0`.

### 3.2 Importer, HTTP API & CLI Surfaces

| Surface | Change |
|---|---|
| **Tautulli** (`TautulliImportOptions`, `RunTautulliImportRequest`, `POST /api/v1/admin/imports/tautulli`, `POST /api/v1/admin/imports/tautulli/uploads/{uploadId}/run`, `TautulliCli`) | Add `upgradeSparsePlays: Boolean = true` (CLI `--no-upgrade-sparse`). Add `historyUpgraded: Int` to `TautulliImportProgress` and `TautulliImportReport`. |
| **Tracearr** (`TracearrImportOptions`, `StartTracearrImportRequest`, `POST /api/v1/admin/imports/tracearr/jobs`, `TracearrCli`) | Add `upgradeSparsePlays: Boolean = true` (CLI `--no-upgrade-sparse`). Add `playsUpgraded: Int` to `TracearrImportProgress`, `TracearrServerImportReport`, and `TracearrImportReport`. |
| **Preflight hint (UI)** | Expose lightweight per-server `sparseNativePlayCount` so Tautulli & Tracearr panels display a contextual callout when sparse native plays exist on the selected target server. |

---

## 4. Post-Hoc Duplicate Reconciliation

### 4.1 Read-Only Scan & Pairwise Clique Clustering (`DuplicateReconciliationService`)

1. **Inputs (`DuplicateReconcileRequest`):**
   - `includeSameServer: Boolean = false` (default: cross-server duplicates only, requiring ≥2 distinct `server_id`s in each cluster).
   - `userAccountIds: Set<String>? = null` (optional scope filter to specific linked accounts or unlinked media users).
   - `serverIds: Set<String>? = null` (optional scope filter).
   - `preferredServerId: String? = null` (optional tiebreaker when richness ties).
   - `sinceMs: Long? = null`, `untilMs: Long? = null` (optional UTC time window).
   - `toleranceMs: Long = DEFAULT_SEMANTIC_DEDUP_TOLERANCE_MS` (`300_000 ms`, bounded `30_000..900_000`).

2. **Streaming Read (`HistoryReadRepository.streamReconcileCandidates(...)`):**
   - Streams from `readDatabase` (`playback_history JOIN history_media_dim JOIN history_stream_profile_dim JOIN history_device_dim`) using JDBC streaming (`fetchSize = 5_000`).
   - Groups by `(canonicalViewerKey, SemanticMediaKey)` using `auth_account_media_users` for linked viewers.
   - For cross-server-only scans (`includeSameServer == false`), skips any `canonicalViewerKey` without ≥2 linked `media_user_id`s across distinct servers.

3. **Pairwise Clique Clustering (`DuplicateClusterer`):**
   - Within each `(canonicalViewerKey, SemanticMediaKey)` bucket (sorted by `effectiveStartMs ASC, effectiveStopMs ASC, id ASC`), builds connected components under `SemanticDeduplicator.isMatch(a, b, toleranceMs)`.
   - Ignores components of size `1` (and single-server components when `includeSameServer == false`).
   - **Clique check:** Verifies every pair `(u, v)` in the component satisfies `SemanticDeduplicator.isMatch(u, v, toleranceMs)`. Non-clique transitive chains are counted in `ambiguousClusters` (up to 25 sample summaries returned) and **never auto-deleted**.
   - Assigns a deterministic `clusterId` and selects `keeper = cluster.minWith(PlayKeeperComparator(preferredServerId, serverMeta))`, with `losers = cluster - keeper`.

### 4.2 Two-Phase Preview → Explicit Apply Contract

1. **`POST /api/v1/admin/imports/reconcile/preview`** (`requireAdmin`, `leaderOnly`, `AdminProbeRateLimiter`):
   - Runs as a single-flight async job (`maxConcurrentJobs = 1`) and caches a `ReconcilePreviewSnapshot` (30-minute TTL) keyed by `previewId`.
   - Returns totals (`playsScanned`, `duplicateClusters`, `playsToRemove`, `watchDurationSecToRemove`, `ambiguousClusters`), `byUser[]`, and `byServer[]` breakdowns.
   - Paginated pair inspection via **`GET /api/v1/admin/imports/reconcile/previews/{previewId}/pairs?offset=0&limit=50`** returning each cluster's `clusterId`, `keeper`, and `losers[]` (title/episode, timestamp, server badge, provenance tier, compact telemetry summary).
   - **`DELETE /api/v1/admin/imports/reconcile/previews/{previewId}`** evicts a cached preview.
2. **`POST /api/v1/admin/imports/reconcile/apply`** (`requireAdmin`, `leaderOnly`):
   - Accepts `{ previewId, excludedClusterIds?: string[] }` so admins can uncheck specific pairs in the preview before applying.
   - Runs as a single-flight `leaderOnly` async job (`GET /api/v1/admin/imports/reconcile/jobs/{jobId}`, `DELETE /api/v1/admin/imports/reconcile/jobs/{jobId}`) under `withBackgroundWritePriority` in chunks of `500` with cooperative cancellation.
   - Calls `playbackWriteRepository.deleteDuplicatesBatch(chunk)` (re-verifying every `keeperId` exists inside the write tx before deleting its `loserId`).
   - On completion with `playsRemoved > 0`: invalidates `StatsResultCache`, `WrappedSnapshotRepository`, `PersonalHighlightsSnapshotRepository`, runs `optimizeQueryPlanner()`, and writes a **structured JSON audit log entry only** (actor, scope, clusters applied/excluded, plays removed, duration reclaimed — **no outbound webhook emitted**).
3. **CLI Parity (`ImportCli.kt`):**
   ```bash
   miru import reconcile \
     [--include-same-server] \
     [--prefer-server <slug-or-uuid>] \
     [--since <ISO-8601>] [--until <ISO-8601>] \
     [--user <account-or-user-id>...] \
     [--tolerance-seconds 300] \
     [--apply]   # dry-run preview by default; requires explicit --apply to delete
   ```

---

## 5. UI/UX Design Decisions (Operate Mode · `DESIGN.md`)

### 5.1 Admin → Import Navigation (`web/src/routes/admin/+page.svelte`)
Extend `IMPORT_SOURCE_OPTIONS` in `SegmentedControl` to four peer tabs:
**`Media Server` | `Tautulli` | `Tracearr` | `Deduplicate`** (deep-linkable via `/admin?section=import&source=reconcile`).

Follows `DESIGN.md` Operate-mode constraints: flat-at-rest `rounded-xl border border-border bg-surface` container, hairline `divide-y divide-border` sections, `rounded-lg bg-elevated/55` inset rows, `font-mono tabular-nums` for counts/durations, `≥12px` floor, zero decorative glow, WCAG 2.2 AA, and `375px`+ mobile parity with `44px` tap targets.

### 5.2 Sparse-Play Upgrade UX (`TautulliImportPanel.svelte` & `TracearrImportPanel.svelte`)
- **Import Options:** `$components/ui/Switch` **`Upgrade sparse native plays`** (default **ON**): *"Backfill codecs, transcode causes, and player details onto matching Plex/Jellyfin native-imported plays on the same server."*
- **Contextual callout:** When the selected server has `sparseNativePlayCount > 0`, show a quiet 1-line notice above the action bar (*"Found `<N>` native-imported plays on `<ServerName>` — matching plays will be upgraded with full telemetry."*).
- **Report KPI Strip:** Display **`Would Upgrade`** (dry run) / **`Upgraded`** (commit) whenever `playsUpgraded > 0`.

### 5.3 Duplicate Reconciliation Workspace (`DuplicateReconciliationPanel.svelte`)

```text
┌────────────────────────────────────────────────────────────────────────────┐
│ Deduplicate Watch History                                                  │
│ Find and remove overlapping plays across linked servers after connecting   │
│ accounts in People. Always keeps the play with richer stream telemetry.    │
├────────────────────────────────────────────────────────────────────────────┤
│ Scope & Tiebreaker                                                         │
│  Preferred server (on tie)  [ Automatic (richest / oldest) ▾ ]             │
│  [ ] Include same-server overlaps (e.g. live tracking + past import)       │
│  ▸ Date range & viewer filter                                              │
├────────────────────────────────────────────────────────────────────────────┤
│ Preview is read-only. Nothing is deleted until you confirm. [Scan History] │
├────────────────────────────────────────────────────────────────────────────┤
│ [Preview ready]  Scanned 48,210 plays · 342 duplicate clusters             │
│  Duplicate Clusters   Plays to Remove   Watch Time Reclaimed   Ambiguous   │
│         342                 342              241h 18m              2       │
│                                                                            │
│  Affected Servers                                                          │
│   Silo (Main)   Keep 12  ·  Remove 330     Plex (Home)  Keep 330 · Remove 12│
│                                                                            │
│  Matched Pairs (showing 1–25 of 342 · 342 selected)                        │
│   [✓] Title & Time               Keep                        Remove        │
│   [✓] Dune: Part Two · Oct 12    [Plex · Tautulli] 4K HEVC   [Silo] 4K HEVC│
│   [✓] Severance S02E01 · Nov 02  [Plex · Live] 1080p Direct  [Plex Native] │
│                                                                            │
│  Tip: Taking a backup in Admin → Backups is recommended before applying.   │
│  (SQLite only)                     [Rescan]  [Remove 342 Duplicate Plays]  │
└────────────────────────────────────────────────────────────────────────────┘
```

- **Per-pair exclusion:** Each matched cluster row includes a `$components/ui/Checkbox` (checked by default) synced across pagination via `excludedClusterIds`; the primary CTA count and reclaimed duration update live as pairs are toggled, and `excludedClusterIds` is sent directly to `POST /api/v1/admin/imports/reconcile/apply`.
- **Destructive confirmation:** `Remove <N> Duplicate Plays` uses `ConfirmDestructiveButton` / confirmation modal stating exact play count, reclaimed duration, and irreversibility (disabled when `selectedCount === 0`), plus a quiet link to **Admin → Backups** when SQLite backups are available.
- **Zero-duplicate & ambiguous states:** Zero matches render a calm `StatusBadge tone="success"` confirmation with no destructive button. Ambiguous 3+ chained clusters render a neutral inset note explaining they were skipped to protect rewatches.

---

## 6. Module Boundaries & Implementation Slices

Konsist boundaries (`ArchitectureBoundaryTest.kt`) hold throughout:
- `PlayRichness.kt` and `DuplicateClusterer.kt` live in `:miru-core` (`importer/core/`) with zero Ktor, Exposed, SQL, HTTP, or concrete adapter imports.
- `DuplicateReconciliationService`, `DuplicateReconciliationJobManager`, and `ReconcileCli` live in `:miru-app` (`importer/reconcile/`), isolated from `importer` (Tautulli), `importer.tracearr..`, `importer.server..`, and concrete media adapters.

| Ticket | Slice | Scope |
|---|---|---|
| **`MRU-286`** | Shared Core & Atomic Rollup Persistence | `PlayRichness`, `DuplicateClusterer`, `upgradeSparseBatch`, `deleteDuplicatesBatch`, `applyRollupDeleteForRecords`, `applyRollupBatchMerge`, read-only candidate queries, dual-DB SQLite + PostgreSQL contract tests |
| **`MRU-287`** | Sparse-to-Rich Play Upgrade Backend & CLI | `SessionSparsePlayUpgrader` in `MiruCanonicalHistoryImportPort` / `HistoryBatchImportSink`, Tautulli & Tracearr opt-out + `playsUpgraded` reports/OpenAPI/CLI, `sparseNativePlayCount` hint |
| **`MRU-288`** | Post-Hoc Duplicate Reconciliation Backend, API & CLI | `DuplicateReconciliationService`, `DuplicateReconciliationJobManager` (preview, paginated pairs, apply with `excludedClusterIds` & audit log only), `AdminImportRoutes`, OpenAPI, `miru import reconcile` CLI, Konsist rule |
| **`MRU-289`** | Admin → Import Deduplicate Tab & Sparse-Upgrade UI | Regenerated `schema.d.ts`, `TautulliImportPanel` & `TracearrImportPanel` upgrade switch/KPI, `DuplicateReconciliationPanel.svelte`, 4th `Deduplicate` tab, Vitest + Playwright E2E + WCAG 2.2 AA + docs/site |
