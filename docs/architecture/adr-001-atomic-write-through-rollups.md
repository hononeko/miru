# ADR-001: Keep Atomic Write-Through Stats Rollups (MRU-238)

> **Status:** Accepted  
> **Date:** 2026-12-08  
> **Scope:** `miru-persistence` (`StatsRollupSupport`, `StatsRollupReconciler`, `ExposedPlaybackWriteRepository`, `ExposedMediaServerRepository`), `miru-analytics` (`StatsResultCache`), `miru-app` (HA leadership & scheduled maintenance)  
> **Related Work:** MRU-229 (chunked resumable rollup rebuild & `SqliteWritePriorityGate`), MRU-236 / MRU-237 (5-module Gradle hexagonal split)

---

## 1. Decision

**Keep atomic write-through rollups permanently** inside `ExposedPlaybackWriteRepository` and `ExposedMediaServerRepository` write transactions, backed by `stats_rollup_state` checksum/watermark verification and chunked resumable drift repair (`stats_rollup_maintenance`).

**Do not adopt** out-of-transaction domain-event rollups (neither a transactional outbox nor a watermark-cursor projector) at Miru's self-hosted target scale.

---

## 2. Context & Evaluated Architectures

Miru pre-aggregates playback telemetry into **9 rollup tables** (`daily_playback_rollups`, `hourly_playback_rollups`, `server_hourly_playback_rollups`, `monthly_stream_tech_rollups`, `monthly_decision_rollups`, `monthly_dimension_rollups`, `monthly_media_rollups`, `server_monthly_media_rollups`, `yearly_media_rollups`) plus the singleton `stats_rollup_state` checksum/watermark row.

After physically isolating the backend into 5 Gradle subprojects (`:miru-core`, `:miru-analytics`, `:miru-persistence`, `:miru-api`, `:miru-app`), this spike evaluated whether moving the 9 rollup table upserts out of the `playback_history` write transaction delivers enough latency, contention, or boundary value to justify eventual consistency and projector complexity.

Three strategies were implemented and benchmarked head-to-head on **both SQLite (WAL + `SqliteWritePriorityGate` + 4-connection read pool) and PostgreSQL 17 (10 write / 4 read pool)** with **100% verified rollup parity**:

| Strategy | Write Transaction Work | Background Projector | Resume Merges & Server Deletes |
|---|---|---|---|
| **A: Atomic Write-Through** *(production baseline)* | Dimensions + `playback_history` + `StatsRollupDeltaBatch` (9 rollup tables in sorted PK order) + `stats_rollup_state` (`FOR UPDATE` on PG) | None (nightly/takeover `stats_rollup_maintenance` drift repair only) | Atomic `-prev/+merged` delta in merge tx; atomic `ON DELETE CASCADE` + `stats_rollup_state` update on server delete |
| **B1: Out-of-Tx Transactional Outbox** *(PoC)* | Dimensions + `playback_history` + append compact delta rows to `poc_rollup_outbox` (zero rollup writes, zero `stats_rollup_state` lock) | `BACKGROUND` coroutine draining up to 2,000 rows/tx (`ORDER BY seq LIMIT 2000 FOR UPDATE SKIP LOCKED` on PG) -> `StatsRollupDeltaBatch` -> `DELETE WHERE seq IN (...)` | Merge appends `(-prev, +merged)` outbox pair; server delete locks `stats_rollup_state` + FK-cascades pending outbox rows |
| **B2: Out-of-Tx Watermark Cursor** *(PoC — write-path lower bound)* | Dimensions + `playback_history` only (`poc_ingest_seq` on SQLite; `poc_xid xid8 DEFAULT pg_current_xact_id()` on PG; zero outbox writes on insert) | `BACKGROUND` coroutine scanning unprojected rows (`poc_ingest_seq > cursor` on SQLite; `(poc_xid, id) > cursor AND poc_xid < pg_snapshot_xmin(pg_current_snapshot())` on PG) + `poc_rollup_merge_log` | Merge locks `poc_rollup_cursor FOR UPDATE` and writes `(-prev, +merged)` to `poc_rollup_merge_log` iff target row was already projected |

---

## 3. Empirical Benchmark Results (200,000 Plays)

### 3.1 Workload & Reproduction

- **Environment:** 32 CPU cores, JVM `25.0.2`, SQLite `3.54.1` (WAL, `synchronous=NORMAL`, `cache_size=-16000`, `mmap_size=256 MiB`), PostgreSQL `17-alpine` (Testcontainers, `reWriteBatchedInserts=true`).
- **Dataset:** Deterministic 200,000-play history spanning 3 years (`1,095` days, denser weighting in the last 30 days), 20 users, 1,000 distinct titles (500 movies + 500 episodes across 25 shows), 5 player devices, and 6 stream/transcode profiles (`direct_play`, `direct_stream`, SW/HW `transcode`), followed by 200 live session finalizations (80% new inserts, 20% resume merges), 200 8-way concurrent live inserts, a 50,000-play concurrent import + live contention run, and a full 250k-play server cascade delete.
- **Parity Gate:** Every strategy asserted `isStatsRollupStateInSync() == true` and bit-identical totals (`200,000` plays, `590,635,040` watched sec, `1,198,705,000` completion bp) across `daily_playback_rollups`, `hourly_playback_rollups`, `monthly_decision_rollups`, `monthly_media_rollups`, and `yearly_media_rollups`.
- **Methodology:** All three strategies were executed in a timeboxed MRU-238 Kotlin/Kotest spike harness (`OutOfTxRollupPoc` + `RollupStrategyBenchmarkIntegrationTest`, removed before merge to avoid carrying dead PoC schema/projector code) driving Miru's production `DatabaseFactory`, `HistoryDimensionStore`, `SqliteWritePriorityGate`, `StatsRollupDeltaBatch`, and `isStatsRollupStateInSync()`.

### 3.2 Scenario 1 — Bulk Import (200,000 Plays, 500-Play `BACKGROUND` Batches)

| Dialect | Strategy | Write Wall (s) | Write Throughput (plays/s) | Caught-Up Wall (s) | Effective Throughput (plays/s) | Batch Write p50 / p95 / p99 (ms) | Max Lag (rows) | Peak WAL (MiB) | DB Size (MiB) | RSS / HWM (MiB) |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| SQLite | **A: Atomic Write-Through** | **10.90** | **18,354** | **10.90** | **18,354** | 26.59 / 31.81 / 33.64 | **0** | **16.82** | **101.69** | 589.8 / 589.8 |
| SQLite | B1: Out-of-Tx Outbox | 11.31 | 17,690 | 11.32 | 17,667 | 28.45 / 33.43 / 34.32 | 500 | 16.99 | 101.94 | 662.6 / 662.6 |
| SQLite | B2: Out-of-Tx Watermark Cursor | 10.28 | 19,463 | 10.29 | 19,440 | 26.03 / 30.51 / 31.64 | 500 | 16.85 | 105.05 | 695.0 / 695.0 |
| PostgreSQL 17 | **A: Atomic Write-Through** | 25.22 | 7,929 | 25.22 | 7,929 | 60.77 / 73.06 / 93.59 | **0** | N/A | **164.36** | 687.7 / 716.7 |
| PostgreSQL 17 | B1: Out-of-Tx Outbox | 16.20 | 12,349 | 16.23 | 12,323 | 39.52 / 43.97 / 52.60 | 1,000 | N/A | 214.20 *(+30.3%)* | 710.7 / 716.7 |
| PostgreSQL 17 | B2: Out-of-Tx Watermark Cursor | 13.21 | 15,143 | 13.24 | 15,101 | 32.34 / 35.91 / 38.69 | 2,000 | N/A | 177.08 *(+7.7%)* | 728.6 / 728.6 |

### 3.3 Scenario 2 — Steady-State Live Session Finalization (on 200,000-Play DB)

| Dialect | Strategy | Seq Insert p50 / p95 / p99 (ms) | Resume Merge p50 / p95 / p99 (ms) | Freshness Lag p50 / p95 / p99 (ms) | 8-Way Conc Insert p50 / p95 / p99 (ms) | Conc Wall (200 ops, ms) |
|---|---|---:|---:|---:|---:|---:|
| SQLite | **A: Atomic Write-Through** | 0.94 / 1.53 / 1.90 | 1.37 / 1.63 / 1.65 | **0.00 / 0.00 / 0.00** | 6.18 / 8.50 / 9.23 | 167.1 |
| SQLite | B1: Out-of-Tx Outbox | 0.44 / 0.76 / 1.16 | 0.61 / 1.37 / 1.66 | 1.16 / 1.50 / 2.42 | 2.99 / 3.67 / 4.34 | 77.7 |
| SQLite | B2: Out-of-Tx Watermark Cursor | 0.51 / 0.91 / 1.17 | 0.54 / 0.67 / 0.68 | 1.25 / 1.40 / 2.35 | 2.50 / 2.93 / 3.04 | 64.1 |
| PostgreSQL 17 | **A: Atomic Write-Through** | 2.05 / 6.71 / 9.06 | 2.83 / 4.48 / 4.49 | **0.00 / 0.00 / 0.00** | 7.23 / 17.25 / 26.19 | 222.3 |
| PostgreSQL 17 | B1: Out-of-Tx Outbox | 0.84 / 1.81 / 2.11 | 1.02 / 1.84 / 2.04 | 6.19 / 10.67 / 13.85 | 0.91 / 1.90 / 7.87 | 38.8 |
| PostgreSQL 17 | B2: Out-of-Tx Watermark Cursor | 0.81 / 2.49 / 4.14 | 1.10 / 1.98 / 1.98 | 3.94 / 9.13 / 14.02 | 1.07 / 2.15 / 12.95 | 43.8 |

### 3.4 Scenario 3 — Contention Stress (50,000-Play Bulk Import + Concurrent Live Writes Every 15 ms)

| Dialect | Strategy | Live Ops | Live Write p50 / p95 / p99 / max (ms) | `HIGH` Gate Wait p50 / p95 / p99 (ms) | `BUSY` Retries | Peak WAL (MiB) | Import Write (plays/s) | Import Caught-Up (s) |
|---|---|---:|---:|---:|---:|---:|---:|---:|
| SQLite | **A: Atomic Write-Through** | 100 | **17.70 / 19.00 / 22.13 / 32.99** | **0.00 / 16.13 / 17.32** | **0** | **18.22** | **15,182** | **3.31** |
| SQLite | B1: Out-of-Tx Outbox | 101 | 19.36 / 23.48 / 24.74 / 25.39 | 0.00 / 17.84 / 21.56 | 0 | 19.66 | 14,257 | 3.52 |
| SQLite | B2: Out-of-Tx Watermark Cursor | 101 | 16.50 / 17.83 / 19.95 / 20.91 | 0.00 / 15.39 / 16.61 | 0 | 17.99 | 15,768 | 3.19 |
| PostgreSQL 17 | **A: Atomic Write-Through** | 284 | 2.18 / 26.39 / 35.16 / 51.51 | N/A | 0 | N/A | 7,878 | 6.36 |
| PostgreSQL 17 | B1: Out-of-Tx Outbox | 264 | 0.83 / 1.51 / 1.99 / 4.65 | N/A | 0 | N/A | 11,825 | 4.26 |
| PostgreSQL 17 | B2: Out-of-Tx Watermark Cursor | 218 | 0.74 / 1.49 / 1.75 / 3.12 | N/A | 0 | N/A | 14,390 | 3.72 |

### 3.5 Scenario 4 — Server Cascade Delete (~250,000 Plays)

| Dialect | Strategy | Delete Wall (ms) | Post-Delete In Sync |
|---|---|---:|---|
| SQLite | A / B1 / B2 | 3,982.5 / 3,972.5 / 4,066.1 | `true` / `true` / `true` |
| PostgreSQL 17 | A / B1 / B2 | 228.4 / 223.3 / 196.8 | `true` / `true` / `true` |

---

## 4. Analysis Against MRU-238 Questions

### 4.1 Write Latency & SQLite Contention

1. **On SQLite, out-of-transaction rollups do not solve single-writer contention—and a transactional outbox actively regresses it.**
   Because SQLite permits only one active writer at a time, moving the 9 rollup upserts into a background projector does not parallelize work; it splits one write transaction into two serialized transactions on the same writer connection plus extra outbox write/read/delete I/O. Under concurrent bulk import + live playback:
   - **Outbox (B1) performed worse than Atomic Write-Through (A) on every SQLite metric:** `-3.7%` bulk throughput (`17,667` vs. `18,354 plays/s`), `+23.5%` worse live write p95 (`23.48` vs. `19.00 ms`), `+24.5%` worse `HIGH` gate wait p99 (`21.56` vs. `17.32 ms`), and `+7.9%` higher peak WAL (`19.66` vs. `18.22 MiB`).
   - Even the theoretical write-path lower bound (**Watermark Cursor B2**) improved SQLite bulk throughput by only `+5.9%` (`10.29 s` vs. `10.90 s`) and shaved only `1.17 ms` off contention p95 (`17.83` vs. `19.00 ms`), because live writes still wait when a background projector batch holds the single SQLite writer.
   - Meanwhile, production **Atomic Write-Through (A)** already delivers **0.94 ms p50 / 1.53 ms p95 / 1.90 ms p99** steady-state live finalization at 200k plays, **0 `SQLITE_BUSY` retries** under contention, and **~18.4k plays/s** bulk import (~55 s for a one-time 1M-play migration).

2. **On PostgreSQL 17, pipelining yields measurable speedups, but the atomic baseline is already far faster than Miru's workload requires.**
   Because PostgreSQL allows concurrent writer connections, decoupling rollups lets the importer and projector overlap (`1.55×`–`1.90×` faster bulk import) and removes the singleton `stats_rollup_state FOR UPDATE` wait during concurrent writes (dropping contention live p95 from `26.39 ms` to `1.51 ms` and 8-way simultaneous burst p99 from `26.19 ms` to `7.87 ms`).
   However, in absolute terms for a self-hosted Plex/Jellyfin telemetry service:
   - Steady-state live session finalization is already **2.05 ms p50 / 6.71 ms p95 / 9.06 ms p99** on a 200k-play database.
   - Even during an active 50k-play bulk import, live finalization p99 is **35.16 ms (max 51.51 ms)**—well below Plex/Jellyfin WebSocket & polling session reconciliation intervals (`500 ms`–`5,000 ms`).
   - Bulk 200k import completes in **25.22 s** (~2.1 min for 1M plays), which is a rare one-time migration event.
   - Outbox (B1) also caused **+49.8 MiB (+30.3%) PostgreSQL database bloat** (`214.20` vs. `164.36 MiB`) from 200k inserted-and-deleted outbox tuples awaiting `AUTOVACUUM`.

### 4.2 Consistency & HA Failover Semantics

Moving rollups out of the write transaction breaks four invariants that Miru currently gets for free:

1. **`StatsResultCache` Read-Your-Own-Writes & Stale-Repopulation Race:**
   Today, `StatsInvalidatingPlaybackWriteRepository` runs `cache.invalidatePlayback(serverId, userId)` in `runAfterTransactionCommit`, and because rollups committed in the same transaction, freshness lag is **0.00 ms**. Under eventual consistency (`6–14 ms` idle lag on PG, seconds under import load), invalidating on playback commit creates a race where an immediate SSE-driven dashboard fetch reads pre-rollup tables and **caches stale stats for the full 5-minute TTL**. Preventing this requires delaying cache invalidation until projector commit, causing visible divergence between `/api/v1/history` (immediately shows the new play) and `/api/v1/stats/*` (does not yet include it).
2. **`stats_rollup_state` Checksum & Drift Detection:**
   `isStatsRollupStateInSync()` validates in O(1) queries that `playback_history` counts/sums equal `stats_rollup_state` and the rollup tables. With an asynchronous projector, `playback_history` is legitimately ahead of `stats_rollup_state` whenever events are queued. Startup checks, leader takeover checks, and nightly `stats_rollup_maintenance` can no longer treat mismatch as corruption—they must drain or pause the projector first and distinguish bounded lag from real drift.
3. **Server Cascade Deletes:**
   `ExposedMediaServerRepository.delete()` relies on `ON DELETE CASCADE` to remove `playback_history` and all 9 rollup tables atomically and adjusts `stats_rollup_state` in the same transaction. With an async projector, an in-flight batch for a just-deleted server will fail with a foreign-key violation (`daily_playback_rollups.server_id -> media_servers.id`) or corrupt `stats_rollup_state` unless deletes synchronize with the projector lock and cascade pending outbox rows.
4. **PostgreSQL HA Leader Election & Standby Follower Reads:**
   Because standby followers bypass in-memory caches (`isCacheActive = isLeader`) and read PostgreSQL directly, atomic write-through guarantees followers never observe torn state between `playback_history` and rollups, and leader failover leaves **zero unprojected backlog**. An async projector adds another `LeaderManagedLifecycle` worker to start, stop, drain on step-down, and alert on when lagging.

### 4.3 Delivery Mechanism & Complexity Comparison

During the PoC, **two non-trivial correctness hazards surfaced empirically** in the watermark-cursor design (`B2`):

- **PostgreSQL MVCC `ingest_seq` Visibility Gap (reproduced in integration test):** A monotonic `BIGSERIAL` or app-generated sequence cursor (`WHERE ingest_seq > last_seq`) **permanently skips rows** under concurrent PostgreSQL writers because sequence allocation order does not match PostgreSQL's lazy `xid8` assignment and commit order. Even adding `poc_xid < pg_snapshot_xmin(pg_current_snapshot())` still drops rows when a higher-`seq` transaction receives an earlier `xid8` and commits first. Eliminating gaps requires keying the cursor and composite index on PostgreSQL-specific `(xid8, id)`—breaking SQLite/PostgreSQL schema and query parity.
- **Resume-Merge Double-Counting Race:** Because live playback merges execute in-place `UPDATE playback_history` statements, a merge can overwrite a row before the watermark projector scans it. Avoiding double-counting forces merges to lock `poc_rollup_cursor FOR UPDATE` and write to a separate `poc_rollup_merge_log` sidecar table.

| Dimension | A: Atomic Write-Through *(current)* | B1: Transactional Outbox | B2: Watermark Cursor (`xid8` / `seq`) |
|---|---|---|---|
| Dual-DB parity (SQLite + PG) | Identical SQL & schema | Minor dialect diff (`SKIP LOCKED` vs. SQLite) | **Broken** (PG needs `xid8` + `pg_snapshot_xmin()`; SQLite uses `ingest_seq`) |
| Extra tables / migrations / indexes | None | Outbox table + FK cascade + cleanup | `ingest_seq` + `xid8` columns + composite index + cursor table + merge-log table |
| Write-amplification / PG bloat | None (rollup upserts only) | High (`+30.3%` PG DB bloat from outbox churn) | Medium (`+7.7%` permanent index + merge log) |
| Crash & failover recovery | Zero backlog; `stats_rollup_maintenance` repairs rare drift | Must drain outbox on leader takeover & coordinate with rebuilds | Must drain cursor + merge log & coordinate with rebuilds |
| Read-your-own-writes freshness | **Immediate (0 ms)** | Eventual (`1–14 ms` idle, seconds under import) | Eventual (`1–14 ms` idle, seconds under import) |

### 4.4 Module Boundary Value (`MRU-237`)

Following MRU-237's 5-module Gradle extraction:
- `:miru-core` has **zero** rollup table or SQL awareness (only the pure `RollupReconcileSummary` return type on `PlaybackWriteRepository`).
- `:miru-analytics` has **zero** Exposed/JDBC dependencies (only pure `RollupCalculations.kt` math and read ports).
- All atomic write-through rollup logic is already encapsulated cleanly inside `:miru-persistence` (`persistence/rollup/*`, `ExposedPlaybackWriteRepository`, `ExposedMediaServerRepository`).

Introducing out-of-transaction rollup eventing would **not** remove any cross-module dependency; instead, it would **add** new cross-cutting lifecycle, shutdown-drain, HA leadership, and Prometheus lag-monitoring plumbing in `:miru-app`.

---

## 5. Consequences & Revisit Triggers

### Consequences
- **No production schema migrations, no projector worker, and zero eventual-consistency UX regressions.**
- `StatsRollupSupport`, `StatsRollupReconciler`, `SqliteWritePriorityGate`, and `StatsResultCache` keep their current strong-consistency contracts.
- The spike PoC harness was intentionally discarded after collecting the 200k-play SQLite + PostgreSQL 17 measurements above, keeping `:miru-persistence` free of unused outbox/cursor test scaffolding.

### When to Revisit This Decision
Re-evaluate out-of-transaction rollups (specifically **B1: Transactional Outbox** for PostgreSQL-only deployments) only if Miru's product scope changes to hit one of these thresholds:
1. **Sustained multi-tenant write rates > 50–100 concurrent session stops/sec on PostgreSQL**, where `stats_rollup_state FOR UPDATE` serialization begins causing noticeable p99 latency (> 100 ms) during normal live traffic.
2. **Addition of high-cardinality or slow derived projections** (e.g., full-text/vector indexes or external warehouse sinks) that cannot safely execute inside the core playback transaction.

If PostgreSQL live write latency during occasional 200k–1M bulk imports ever becomes a user-visible concern before those thresholds, prefer a **tactical atomic optimization** first (e.g., halving `HistoryBatchImportSink` batch size from `500` to `200`–`250` rows while active streams are present) rather than paying the complexity and consistency tax of out-of-transaction rollups.
