# ADR-005: Sparse-to-Rich Play Upgrade & Post-Hoc Duplicate Reconciliation

> **Status:** Implemented  
> **Date:** 2026-12-21  
> **Scope:** `miru-core` (`importer/core/`, `persistence/model/`, `persistence/repository/`), `miru-persistence` (`ExposedPlaybackWriteRepository`, `ExposedHistoryReadRepository`, `StatsRollupSupport`, dual-DB partial index migration), `miru-analytics` (`StatsInvalidatingPlaybackWriteRepository`), `miru-api` (`AdminImportRoutes`, `importer/`, `openapi.yaml`), `miru-app` (`importer/core/`, `importer/`, `importer/tracearr/`, `importer/reconcile/`, `ImportCli`), `web/` (`Admin → Import`, `TautulliImportPanel`, `TracearrImportPanel`, `DuplicateReconciliationPanel`)  
> **Related Work:** `MRU-286` (shared `PlayRichness`, `DuplicateClusterer`, partial index migration & atomic rollup batch ops), `MRU-287` (sparse-to-rich play upgrade, Tier-2 live-play dedup & cross-manager job coordination for Tautulli & Tracearr), `MRU-288` (bounded-memory post-hoc duplicate reconciliation service, HTTP API & CLI), `MRU-289` (Admin → Import Deduplicate tab & sparse-play upgrade UI), [`docs/architecture/adr-004-native-history-import-and-cross-server-dedup.md`](adr-004-native-history-import-and-cross-server-dedup.md), [`docs/architecture/adr-001-atomic-write-through-rollups.md`](adr-001-atomic-write-through-rollups.md), [`DESIGN.md`](../../DESIGN.md)

---

## 1. Decision

1. **One minimal, expand-safe partial index migration — zero table or column changes.** Both features reuse existing `playback_history`, content-addressed dimension tables (`history_device_dim`, `history_stream_profile_dim`, `history_media_dim`), `auth_account_media_users`, and Miru's nine write-through stats rollup tables. Because plain `UNIQUE (external_import_key)` B-tree indexes cannot accelerate `LIKE 'plex-native:%'` prefix predicates on PostgreSQL (UTF-8/ICU collation) or SQLite (case-insensitive `LIKE`), we add one expand-only partial index (`idx_playback_history_sparse_native` on `(server_id, stopped_at_ms DESC) WHERE external_import_key LIKE 'plex-native:%' OR external_import_key LIKE 'jellyfin-native:%'`, built with `CREATE INDEX CONCURRENTLY` + `executeInTransaction=false` on PostgreSQL). The index occupies ~0 bytes when no sparse native plays exist and makes both sparse-count hints and upgrade candidate lookups O(sparse rows) instead of full per-server heap scans.
2. **Share one pure `PlayRichness` evaluator (`:miru-core`), two atomic write-through rollup batch primitives (`:miru-persistence`), and explicit cache invalidation (`:miru-analytics`):**
   - `PlaybackWriteRepository.upgradeSparseBatch(...)` backed by batched `applyRollupBatchMerge(...)`.
   - `PlaybackWriteRepository.deleteDuplicatesBatch(...)` backed by `applyRollupDeleteForRecords(...)` with in-transaction keeper existence verification.
   - Both execute inside `withBackgroundWritePriority`, acquire `FOR UPDATE` on `stats_rollup_state` (PostgreSQL), maintain cursor-scoped `rebuildMaxStoppedAtMs` during active chunked rebuilds, and ship with 1:1 SQLite + PostgreSQL parity in `RepositoryContractSpec` verified table-for-table (all 9 rollup tables including `MonthlyDimensionRollupsTable`) against a clean `reconcileStatsRollupsInTransaction` rebuild.
   - `StatsInvalidatingPlaybackWriteRepository` replaces Kotlin `by delegate` with explicit delegation overriding both new write methods so `StatsResultCache` invalidation can never be silently bypassed.
3. **Sparse-to-Rich Play Upgrade + Live-Play Semantic Dedup on Tautulli & Tracearr (Ingest-Time):**
   - **Same-server only** (`existing.serverId == incoming.serverId && existing.userId == incoming.userId`). Cross-server overlaps are never rewritten across servers.
   - **ON by default** on Tautulli and Tracearr whenever sparse native plays exist on the target server (`upgradeSparsePlays = true`, CLI `--no-upgrade-sparse`). Targets sparse native imports only (`plex-native:` / `jellyfin-native:`), unconditionally accepts rich upgrades without synthetic-duration score inversion, and replaces `external_import_key` with the richer source's key (`tautulli:<serverId>:<refId>` / `tracearr:<serverId>:<chainId>`) so re-imports hit Tier 1 O(1) while native re-imports still skip at Tier 2.
   - **Also enable Tier-2 semantic deduplication against existing/live Miru plays by default** on Tautulli and Tracearr (`deduplicateExistingPlays = true`, CLI `--no-semantic-dedup`) so importing historical archives after live Miru tracking no longer creates same-server duplicates next to live plays.
4. **Bounded-Memory Post-Hoc Duplicate Reconciliation (Admin Maintenance + CLI):**
   - Lives as a 4th peer tab (**`Deduplicate`**) inside **Admin → Import** (`Media Server | Tautulli | Tracearr | Deduplicate`), plus CLI `miru import reconcile`.
   - Scans via a **two-pass, per-viewer bounded-memory pipeline** safe within Miru's default `512 MiB` Helm container memory limit (compact primitive candidates during clustering; ID-only `ReconcilePreviewSnapshot` with on-demand pair detail hydration on `GET /previews/{previewId}/pairs`).
   - Uses **pairwise clique clustering** via `SemanticDeduplicator` (flagging non-clique chains as `ambiguousClusters` and never auto-deleting them), selects a deterministic keeper via `PlayRichness` + optional `preferredServerId`, supports **per-pair exclusion** (`excludedClusterIds`), enforces an async **two-phase Preview → Explicit Apply** workflow, coordinates mutual exclusion across all import/reconcile job managers via a shared `ImportOperationCoordinator`, and emits a **structured JSON audit log only** (no outbound webhook).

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

**Telemetry-presence richness score (`0..9` deterministic points):**
Explicitly excludes duration, `viewOffsetMs`, and `pausedDurationSec` because Plex/Jellyfin native imports synthesize `startedAtMs = stop - durationMs`, `watchedDurationSec = durationMs / 1000`, and `viewOffsetMs = durationMs` (which would falsely outscore short/audio Tautulli rows), and because `pausedDurationSec > 0` reflects viewer behavior rather than telemetry fidelity.

| Signal | Weight | Rationale |
|---|---|---|
| `videoCodec != null || audioCodec != null` | `+2` | Core stream media telemetry absent from Plex/Jellyfin native logs |
| `videoDecision != null || audioDecision != null` (or non-default `streamDecision != "direct_play"`) | `+2` | Genuine server-reported play decision vs fallback `"direct_play"` |
| `primaryTranscodeCause != null || container != null || bandwidthKbps != null` | `+2` | Enriched transcode-cause, container, or measured bitrate telemetry |
| `videoResolution != null || audioChannels != null` | `+1` | Source stream geometry/channel metadata |
| `playerProduct != null || playerName != null` | `+1` | Resolved client/player identity |
| `playerPlatform != null || ipAddress != null || location != null` | `+1` | Platform or network origin |

Derived coarse band: `hasStreamTelemetry = (provenanceTier != SPARSE_NATIVE) && (videoCodec != null || audioCodec != null || videoDecision != null || audioDecision != null || streamDecision != "direct_play" || primaryTranscodeCause != null || container != null || bandwidthKbps != null)`.

**Upgrade eligibility check (`canUpgrade(existing, incoming)`):**
- `existing.serverId == incoming.serverId && existing.userId == incoming.userId`
- `isSparseNativeImportKey(existing.externalImportKey)` is `true`
- `incoming.provenanceTier.rank > PlayProvenanceTier.SPARSE_NATIVE.rank`
- No fragile `richnessScore >=` gate: any genuine `tautulli:` / `tracearr:` play carries real measured timestamps and watch duration instead of a single synthesized `viewedAt`/`LastPlayedDate`, so it always improves a sparse native row even for audio tracks or short streams lacking video codecs.

**Reconciliation keeper comparator (`PlayKeeperComparator`):**
Aligned directly with the UI's *"Always keeps richer stream telemetry; preferred server breaks ties between full-telemetry plays"* promise:
1. Non-sparse provenance over sparse native (`provenanceTier != SPARSE_NATIVE`).
2. Coarse telemetry band (`hasStreamTelemetry == true` over `false`).
3. Optional admin-specified `preferredServerId` match (`1` vs `0`) — breaks ties cleanly between two rich sources (e.g., Plex Tautulli vs. Silo native) without random 1-point flips.
4. Higher `PlayProvenanceTier.rank` (`LIVE_MIRU` > `RICH_IMPORT` > `SPARSE_NATIVE`).
5. Higher fine `richnessScore` (`0..9`).
6. Connected (non-placeholder, `hasEncryptedToken`) server over offline placeholder server.
7. Older server (`server.createdAtMs ASC`), then earlier `startedAtMs ASC`, then `id ASC` (100% deterministic).

### 2.2 Partial Index Migration & Atomic Write-Through Rollup Batch Operations (`:miru-persistence`)

**Expand-safe partial index migration (SQLite + PostgreSQL 1:1):**
- PostgreSQL (`<script>.sql` + `<script>.sql.conf` with `executeInTransaction=false`):
  ```sql
  CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_playback_history_sparse_native
      ON playback_history (server_id, stopped_at_ms DESC)
      WHERE external_import_key LIKE 'plex-native:%' OR external_import_key LIKE 'jellyfin-native:%';
  ```
- SQLite (`<script>.sql`):
  ```sql
  CREATE INDEX IF NOT EXISTS idx_playback_history_sparse_native
      ON playback_history (server_id, stopped_at_ms DESC)
      WHERE external_import_key GLOB 'plex-native:*' OR external_import_key GLOB 'jellyfin-native:*';
  ```
  *(Note: SQLite `LIKE` is case-insensitive by default and cannot use partial-index predicates reliably without `GLOB`, so SQLite queries use `GLOB` matching the partial index predicate while PostgreSQL queries use the identical `LIKE` predicate matching its partial index.)*

**Atomic rollup batch primitives on `PlaybackWriteRepository` & `StatsRollupSupport`:**

1. **`upgradeSparseBatch(upgrades: List<PlaybackHistoryUpgrade>): Either<MiruError.PersistenceError, Int>`**
   - Each `PlaybackHistoryUpgrade(targetId, upgradedRecord)` targets one existing `playback_history.id`.
   - Inside a single write transaction (`database.exposedQuery("playback_history_upgrade_sparse_batch")`):
     1. Loads existing rows (`playbackHistoryWithDimensions()` + `deviceDimId`, `streamProfileDimId`, `mediaDimId`, `HistoryMediaDimTable.mediaEntityId`) for all `targetId`s in chunks of `500`.
     2. Re-verifies inside the write transaction that each target row still exists, still matches `(serverId, userId)`, and still has `isSparseNativeImportKey(existing.externalImportKey)` (guards against concurrent races).
     3. Re-checks `external_import_key` uniqueness for the incoming richer keys so a race cannot trigger a unique-constraint failure.
     4. Resolves new `deviceDimId`, `streamProfileDimId`, and upgrades `mediaDimId` (plus `playback_history.rating_key` in lockstep) whenever existing media metadata is incomplete: `durationMs == 0L && incoming.durationMs > 0L`, or missing `librarySectionKey`, `providerGuid`, `parentIndex`/`mediaIndex`, `year`, or `thumbPath` — in one batched `dimensionStore.resolveForRecords(...)` call.
     5. Updates each row's columns in `playback_history` (`external_import_key`, `view_offset_ms`, `watched_duration_sec`, `paused_duration_sec`, `completion_percent`, `is_watched`, `bandwidth_kbps`, `ip_address`, `location`, `device_dim_id`, `stream_profile_dim_id`, `started_at_ms`, `stopped_at_ms`, plus `media_dim_id` & `rating_key` when hydrated), preserving `id`, `server_id`, `user_id`, and `live_session_key`.
     6. Calls `applyRollupBatchMerge(...)` (explicitly **never** reusing single-row `mergedRollupAfterRecord`, which omits `media` changes): emits `sign = -1` (old row + old dims + `oldMediaEntityId`) and `sign = +1` (full upgraded row + new dims + `newMediaEntityId`) into a single `StatsRollupDeltaBatch`, also backfilling `media_entity_id` on `nonPositive` media-rollup updates when net `playCount == 0` and `newMediaEntityId != null`. Updates `stats_rollup_state` (`FOR UPDATE` on PostgreSQL) and handles active chunked rebuild cursors.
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
        - Emits `sign = -1` for every covered deleted row into `StatsRollupDeltaBatch` (`applyToDatabase()` deletes any rollup row whose `play_count <= 0`).
        - Decrements `history_row_count` / `history_sum_watched_sec` / `history_sum_completion_bp` (or `rebuild_*` columns during an active rebuild). When recomputing `history_max_stopped_at_ms` (or `rebuild_max_stopped_at_ms`), sets `null` when count reaches `0`, and during an active rebuild strictly bounds the `MAX(stopped_at_ms)` query to rows covered by `(rebuild_cursor_stopped_at_ms, rebuild_cursor_id)` so uncovered rows never corrupt `canResumeRollupRebuild()`.

3. **Explicit `StatsResultCache` invalidation (`StatsInvalidatingPlaybackWriteRepository`):**
   - Replace Kotlin `PlaybackWriteRepository by delegate` with explicit method delegation so new write methods (`upgradeSparseBatch`, `deleteDuplicatesBatch`, and any future writes) can never silently bypass `StatsResultCache.invalidateAll()`.
   - Dual-DB `RepositoryContractSpec` tests must verify not only `isStatsRollupStateInSync()`, but full table-by-table equivalence across all 9 rollup tables (including `MonthlyDimensionRollupsTable`) against a fresh `reconcileStatsRollupsInTransaction` rebuild.

---

## 3. Sparse-to-Rich Play Upgrade & Live-Play Semantic Dedup (Ingest-Time)

### 3.1 Pipeline Integration (`MiruCanonicalHistoryImportPort` & `HistoryBatchImportSink`)

Extend `CanonicalImportOptions`:
```kotlin
val upgradeSparsePlays: Boolean = false // set true by default in Tautulli/Tracearr
```
Extend `CanonicalImportResult`, `BatchFlushDelta`, `SinkUserTallies`, and `CanonicalImportUserSummary` with `playsUpgraded: Int = 0`.

**Zero-cost fast path when no sparse plays exist:**
- At import session start, when `options.upgradeSparsePlays == true` and `historyReadRepository != null`, query `historyReadRepository.listSparseNativeUpgradeCandidates(serverId, minStoppedAtMs)` — backed directly by `idx_playback_history_sparse_native`.
- If the result is empty (`0` sparse rows on this server), skip building the upgrade index completely — zero memory overhead and zero latency impact for users who never ran native import first.

**When sparse candidates exist (`SessionSparsePlayUpgrader`):**
1. Indexes candidates in a compact `SemanticUpgradeIndex` keyed by `(userId, SemanticMediaKey)` (reusing `SemanticDeduplicator` window logic with ADR-004's proportional short-span tolerance cap, storing `(startedAtMs, stoppedAtMs, playId)`).
2. Inside `HistoryBatchImportSink.flushWithPrecheck(...)`, for each record passing Tier 1 (`external_import_key` not already in DB):
   - Check `SessionSparsePlayUpgrader.findUpgradeTarget(record)`:
     - Resolves existing `media_entity_id` in batch via `historyReadRepository.resolveExistingMediaEntityIds(...)`.
     - Finds all unclaimed sparse candidates in `(record.userId, mediaKeys)` matching `SemanticDeduplicator.isMatch(...)`.
     - **0 matches** → proceeds to Tier 2 semantic dedup (if enabled, skipping overlaps with live Miru or cross-server plays) and then inserts if still unmatched.
     - **1 match** → marks `target.id` as claimed in `claimedTargetIds` and routes record to `toUpgrade`.
     - **≥2 matches** → if one candidate is uniquely closest in `|stoppedAtMs - candidate.stoppedAtMs|` by a clear margin (`<= 10_000 ms` while the second-closest is `>= 60_000 ms` away), select that candidate; otherwise treat as **truly ambiguous**, leave sparse rows untouched, **skip inserting the ambiguous record** (preventing a 3rd duplicate row), increment `playsSkippedSemanticDuplicate`, and emit a bounded warning advising post-hoc review in **Deduplicate**.
   - On `dryRun = true`: increments `playsUpgraded` (and per-user `playsUpgraded`) without writing.
   - On `dryRun = false`: commits `toUpgrade` via `withBackgroundWritePriority { playbackHistoryRepository.upgradeSparseBatch(toUpgrade) }` and `toInsert` via `insertBatchIfAbsentByImportKey(toInsert)`.
   - Post-import invalidation triggers whenever `historySink.importedCount > 0 || historySink.upgradedCount > 0`.

### 3.2 Cross-Manager Job Exclusion (`ImportOperationCoordinator`)
Introduce a lightweight shared `ImportOperationCoordinator` across `TautulliImportJobManager`, `TracearrImportJobManager`, `MediaServerHistoryImportJobManager`, and `DuplicateReconciliationJobManager` so mutating import/reconcile operations never run concurrently against `playback_history` (returning `409 Conflict` with a clear message naming the active operation).

### 3.3 Importer, HTTP API & CLI Surfaces

| Surface | Change |
|---|---|
| **Tautulli** (`TautulliImportOptions`, `RunTautulliImportRequest`, `POST /api/v1/admin/imports/tautulli`, `POST /api/v1/admin/imports/tautulli/uploads/{uploadId}/run`, `TautulliCli`) | Add `upgradeSparsePlays: Boolean = true` (CLI `--no-upgrade-sparse`) and `deduplicateExistingPlays: Boolean = true` (CLI `--no-semantic-dedup`, wired to `CanonicalImportOptions.deduplicateCrossServer`). Add `historyUpgraded: Int` and `historySkippedSemanticDuplicate: Int` to `TautulliImportProgress` and `TautulliImportReport`. |
| **Tracearr** (`TracearrImportOptions`, `StartTracearrImportRequest`, `POST /api/v1/admin/imports/tracearr/jobs`, `TracearrCli`) | Add `upgradeSparsePlays: Boolean = true` (CLI `--no-upgrade-sparse`) and `deduplicateExistingPlays: Boolean = true` (CLI `--no-semantic-dedup`). Add `playsUpgraded: Int` and `playsSkippedSemanticDuplicate: Int` to `TracearrImportProgress`, `TracearrServerImportReport`, and `TracearrImportReport`. |
| **Lazy sparse-count hint (UI)** | Expose `sparseNativePlayCount` lazily via import preflight / target-server lookup (backed by `idx_playback_history_sparse_native`, **never** piggybacked onto hot `/api/v1/servers` polling) so Tautulli & Tracearr panels display a contextual callout only when sparse native plays exist on the selected server. |

---

## 4. Post-Hoc Duplicate Reconciliation

### 4.1 Bounded-Memory Two-Pass Scan & Pairwise Clique Clustering (`DuplicateReconciliationService`)

Designed to stay safely inside Miru's default `512 MiB` Helm container memory limit (`charts/miru/values.yaml`) even on 500k–1M play databases:

1. **Inputs (`DuplicateReconcileRequest`):**
   - `includeSameServer: Boolean = false` (cross-server duplicates only by default in API/CLI; UI auto-selects `true` when 0 linked multi-server accounts exist).
   - `userAccountIds: Set<String>? = null` (optional scope filter to specific linked accounts or unlinked media users).
   - `serverIds: Set<String>? = null` (optional scope filter).
   - `preferredServerId: String? = null` (optional tiebreaker between full-telemetry sources).
   - `sinceMs: Long? = null`, `untilMs: Long? = null` (optional UTC time window).
   - `toleranceMs: Long = DEFAULT_SEMANTIC_DEDUP_TOLERANCE_MS` (`300_000 ms`, bounded `30_000..900_000`, subject to ADR-004's proportional short-span cap).

2. **Two-Pass Per-Viewer Streaming Read (`HistoryReadRepository.streamReconcileCandidates(...)`):**
   - Resolves candidate canonical viewers from `auth_account_media_users` + `users`. For cross-server-only scans (`includeSameServer == false`), skips any viewer without ≥2 linked `media_user_id`s across distinct servers.
   - Processes **one canonical viewer at a time** (keeping peak heap proportional to one viewer's multi-play items, not the entire database) using JDBC streaming (`fetchSize = 5_000`) on `readDatabase`.
   - Pass 1 reads **compact primitives only** (no titles, codec strings, or player strings — `PlayRichness` score and `hasStreamTelemetry` are derived from lightweight column null/boolean checks during row read): `(id, serverId, userId, mediaEntityId, episodeDiscriminator, mediaType, startedAtMs, stoppedAtMs, watchedDurationSec, provenanceTier, hasStreamTelemetry, richnessScore)`.
   - Within each `(viewer, SemanticMediaKey)` bucket sorted by `(effectiveStartMs ASC, effectiveStopMs ASC, id ASC)`, builds connected components under `SemanticDeduplicator.isMatch(a, b, toleranceMs)`.
   - Ignores components of size `1` (and single-server components when `includeSameServer == false`).
   - **Clique check (`DuplicateClusterer`):** Verifies every pair `(u, v)` in the component satisfies `SemanticDeduplicator.isMatch(u, v, toleranceMs)`. Non-clique transitive chains are counted in `ambiguousClusters` (up to 25 sample IDs retained for display hydration) and **never auto-deleted**.
   - Assigns a deterministic `clusterId` and selects `keeper = cluster.minWith(PlayKeeperComparator(preferredServerId, serverMeta))`, with `losers = cluster - keeper`.
   - **Known limitation (explicit):** Reconciliation matches strictly by `media_entity_id`. Historical imports lacking external GUIDs (e.g., deleted items from old Tautulli DBs whose title or release year differs from a newer server) remain distinct `media_entities` and are not auto-matched.

### 4.2 Async Two-Phase Preview → Explicit Apply Contract

1. **Async Preview (`requireAdmin`, `leaderOnly`, `AdminProbeRateLimiter` on `POST`):**
   - **`POST /api/v1/admin/imports/reconcile/preview`** (`202 Accepted`): starts an async single-flight preview job (returning `{ previewId, status: "RUNNING", progress }`), sharing the single-flight slot with apply jobs and respecting `ImportOperationCoordinator`.
   - **`GET /api/v1/admin/imports/reconcile/previews/{previewId}`**: polls preview job status (`RUNNING` | `COMPLETED` | `FAILED`), progress (`viewersScanned`, `playsScanned`), and summary totals (`playsScanned`, `duplicateClusters`, `playsToRemove`, `watchDurationSecToRemove`, `ambiguousClusters`, `byUser[]`, `byServer[]`, `ambiguousSamples[]`).
   - **`ReconcilePreviewSnapshot` (30-minute TTL, ID-only):** Caches only compact cluster descriptors `(clusterId, keeperId, loserIds, watchDurationSec, mediaEntityId)` + aggregate totals (~hundreds of KiB even for tens of thousands of duplicates). Evaporates cleanly on server restart / leader failover (`404 Not Found` prompts Rescan).
   - **`GET /api/v1/admin/imports/reconcile/previews/{previewId}/pairs?offset=0&limit=50`**: hydrates display details (`title`, `grandparentTitle`, `parentIndex`/`mediaIndex`, timestamps, server badge, provenance tier, compact telemetry summary) **on demand for the requested page only** via `HistoryReadRepository.findReconcilePlayDetailsByIds(...)`.
   - **`DELETE /api/v1/admin/imports/reconcile/previews/{previewId}`**: cancels a running preview job or evicts a completed preview snapshot (`204 No Content`).
2. **Explicit Apply (`requireAdmin`, `leaderOnly`, `AdminProbeRateLimiter` on `POST`):**
   - **`POST /api/v1/admin/imports/reconcile/apply`** (`202 Accepted`): accepts `{ previewId, excludedClusterIds?: string[] }` (validating `previewId` is `COMPLETED` and `excludedClusterIds` belong to that preview), acquires the shared `ImportOperationCoordinator` mutating lock, and launches an async apply job under `withBackgroundWritePriority` in chunks of `500` with cooperative cancellation.
   - **`GET /api/v1/admin/imports/reconcile/jobs/{jobId}`** & **`DELETE /api/v1/admin/imports/reconcile/jobs/{jobId}`**: poll progress / cancel apply job.
   - Calls `playbackWriteRepository.deleteDuplicatesBatch(chunk)` (re-verifying every `keeperId` exists inside the write tx before deleting its `loserId`).
   - On completion with `playsRemoved > 0`: `StatsInvalidatingPlaybackWriteRepository` invalidates `StatsResultCache` per committed chunk; post-job invalidation clears `WrappedSnapshotRepository`, `PersonalHighlightsSnapshotRepository`, runs `optimizeQueryPlanner()`, and writes a **structured JSON audit log entry only** (actor, scope, clusters applied/excluded, plays removed, duration reclaimed — **no outbound webhook emitted**).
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

### 5.2 Sparse-Play Upgrade & Live-Play Dedup UX (`TautulliImportPanel.svelte` & `TracearrImportPanel.svelte`)
- **Import Options:**
  - `$components/ui/Switch` **`Upgrade sparse native plays`** (default **ON**): *"Backfill codecs, transcode causes, and player details onto matching Plex/Jellyfin native-imported plays on the same server."*
  - `$components/ui/Switch` **`Skip plays already in Miru`** (default **ON**): *"Skip plays matching an existing live-tracked or cross-server play for the same viewer and title."*
- **Contextual callout:** When the selected server has `sparseNativePlayCount > 0`, show a quiet 1-line notice above the action bar (*"Found `<N>` native-imported plays on `<ServerName>` — matching plays will be upgraded with full telemetry."*).
- **Report KPI Strip:** Display **`Would Upgrade`** (dry run) / **`Upgraded`** (commit) whenever `playsUpgraded > 0`, and **`Matched Existing`** whenever `playsSkippedSemanticDuplicate > 0`.

### 5.3 Duplicate Reconciliation Workspace (`DuplicateReconciliationPanel.svelte`)

```text
┌────────────────────────────────────────────────────────────────────────────┐
│ Deduplicate Watch History                                                  │
│ Find and remove overlapping plays across linked servers or live tracking.  │
│ Rich stream telemetry always beats sparse imports; preferred server breaks │
│ ties between full-telemetry plays.                                         │
├────────────────────────────────────────────────────────────────────────────┤
│ Scope & Tiebreaker                                                         │
│  Preferred server (on tie)  [ Automatic (live / oldest) ▾ ]                │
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

- **Smart scope defaults:** When Miru has `0` linked multi-server accounts (single-server install or unlinked multi-server setup), automatically default **`Include same-server overlaps`** to **ON** so admins never get a confusing guaranteed-empty scan. When multiple servers exist with unlinked users, show a quiet inset notice linking to **People** (`/users`) explaining that cross-server deduplication requires linked accounts.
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
| **`MRU-286`** | Shared Core, Partial Index & Atomic Rollup Persistence | `PlayRichness` (telemetry-only score, unconditional sparse upgrade, aligned `PlayKeeperComparator`), `DuplicateClusterer`, dual-DB partial index migration (`idx_playback_history_sparse_native`), `upgradeSparseBatch`, `deleteDuplicatesBatch`, `applyRollupDeleteForRecords` (cursor-scoped `rebuildMaxStoppedAtMs`), `applyRollupBatchMerge`, explicit `StatsInvalidatingPlaybackWriteRepository` delegation, bounded-memory candidate & detail hydration queries, 9-table SQLite + PostgreSQL contract tests |
| **`MRU-287`** | Sparse-to-Rich Play Upgrade, Live Dedup & Job Coordination | `SessionSparsePlayUpgrader` (partial-indexed fast path, ambiguity skip-without-duplicate), Tautulli & Tracearr `upgradeSparsePlays = true` + `deduplicateExistingPlays = true` (CLI `--no-upgrade-sparse` / `--no-semantic-dedup`), `ImportOperationCoordinator` cross-manager exclusion lock, lazy `sparseNativePlayCount` hint, OpenAPI & CLI |
| **`MRU-288`** | Bounded-Memory Post-Hoc Reconciliation Backend, API & CLI | Two-pass/per-viewer `DuplicateReconciliationService`, `DuplicateReconciliationJobManager` (async preview polling, ID-only 30m `ReconcilePreviewSnapshot`, on-demand page hydration, shared `ImportOperationCoordinator`, `excludedClusterIds`, audit log only), `AdminImportRoutes`, OpenAPI, `miru import reconcile` CLI, Konsist rule |
| **`MRU-289`** | Admin → Import Deduplicate Tab & Sparse-Upgrade UI | Regenerated `schema.d.ts`, `TautulliImportPanel` & `TracearrImportPanel` upgrade + live-dedup switches & KPIs, `DuplicateReconciliationPanel.svelte` (smart single-server default, async preview polling, per-pair checkboxes, destructive confirmation), 4th `Deduplicate` tab, Vitest + Playwright E2E + WCAG 2.2 AA + docs/site |
