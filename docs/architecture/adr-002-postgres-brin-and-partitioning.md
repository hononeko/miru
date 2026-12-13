# ADR-002: PostgreSQL BRIN Index & Optional Declarative Yearly Partitioning (MRU-232)

> **Status:** Accepted  
> **Date:** 2026-12-13  
> **Scope:** `miru-persistence` (`PostgresStorageTuning`, `DatabaseFactory`, `ExposedAnalyticsQueryRepository`, `ExposedHistoryReadRepository`, `StatsRollupSupport`, `StatsRollupReconciler`), `miru-core` (`DatabaseConfig.Postgres`), `miru-api` (`StreamingJsonWriter`, `ProblemDetails`, `TautulliCompatJson`)  
> **Related Work:** `docs/architecture/scaling-to-1m-plays.md` (Proposal 7, Steps 1 & 3), `ADR-001` (`MRU-238`), `V55` (`MRU-223`)

---

## 1. Decision

1. **Expose the PostgreSQL `BRIN` index on `playback_history(stopped_at_ms)` as an opt-in configuration option (`DATABASE_PG_BRIN_ENABLED=true`, default `false`)** via `PostgresStorageTuning.reconcileBrinIndex(...)` (`CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_playback_history_stopped_at_brin ON playback_history USING brin (stopped_at_ms) WITH (pages_per_range = 32, autosummarize = on)` when enabled, and automatic online `DROP INDEX CONCURRENTLY IF EXISTS idx_playback_history_stopped_at_brin` when set back to `false`), paired with an automatic startup `pg_stats.correlation` health check warning when `|correlation| < 0.5`.
2. **Do not create `BRIN` unconditionally in Flyway migrations** because empirical testing on PostgreSQL 16 and 17 revealed a severe planner regression (`indxpath.c` bitmap-index pruning -> full-table `Seq Scan`, **4× slower** on narrow partial-month queries) whenever `playback_history.stopped_at_ms` has low physical correlation (e.g. unsorted bulk imports or heavily updated tables).
3. **Do not enable declarative yearly partitioning on `playback_history` by default.** Keep `playback_history` unpartitioned for standard and 1M–5M-play deployments, where atomic write-through rollups (`ADR-001`) + direct JDBC + SQL-pushed daily media buckets + optional `BRIN` already outperform partitioning without primary-key/uniqueness or multi-partition planning overhead.
4. **Document an opt-in declarative yearly partitioning blueprint and revisit triggers** below for multi-million-play (`>= 5M–10M+`) PostgreSQL installations whose primary requirement is instant old-year retention purging (`DETACH`/`DROP PARTITION`) or bounding hot-year B-tree working sets.

---

## 2. Empirical Benchmark Results (1,000,000 Plays, PostgreSQL 16 & 17)

### 2.1 Environment & Workload

- **Engine:** `postgres:17-alpine` (`shared_buffers=128MB`, `work_mem=32MB`, `maintenance_work_mem=256MB`, default `random_page_cost=4.0`), plus `postgres:16-alpine` verification for the uncorrelated-table planner case.
- **Correlated Datasets (`1,000,000` plays across 5 years `2022–2026`, exact V62 star schema, `159 MB` heap, `432 MB` B-tree indexes):**
  - **Single-server chronological (`ph_single`):** `1,000,000` plays appended chronologically (`correlation = 1.0`).
  - **Two-server interleaved (`ph_multi`):** `700,000` `srv-1` plays (`2022–2026`) followed by `300,000` `srv-2` plays (`2022–2026`, `correlation = 0.58`).
- **Uncorrelated Dataset (`100,000` plays across 3 years, random insertion order, `correlation = 0.007`):** reproduces unsorted imports / `PostgresRepositoryIntegrationTest` 100k latency suite.

### 2.2 Correlated 1,000,000-Play Comparison (Default PG 17 `random_page_cost=4.0`)

| Workload (`1,000,000` plays) | Baseline (B-tree only) | + BRIN `minmax` (`40 KB`) | + BRIN `minmax_multi` (`168–200 KB`) | Yearly Partitioned (`6` partitions) |
|---|---:|---:|---:|---:|
| **30d `forEachDailyMediaPlay` (no `ORDER BY`, `16.4k` rows)** | `5.43 ms` (`1-srv`) / `4.35 ms` (`2-srv`) | **`3.90 ms`** (`-28%`, `404` bufs) / **`4.04 ms`** (`459` bufs) | `4.03 ms` / `4.14 ms` | `5.27 ms` (`Append`) |
| **90d `forEachDailyMediaPlay` (no `ORDER BY`, `49.3k` rows)** | `12.74 ms` (`1-srv`) / `11.32 ms` (`2-srv`) | **`9.67 ms`** (`-24%`, `1,041` bufs) / **`9.77 ms`** (`-14%`, `1,128` bufs) | `10.02 ms` / `9.81 ms` | `14.75 ms` |
| **365d wide media scan (`200k` rows, 20%)** | `32.63 ms` (`4,884` bufs; `987` B-tree) / `25.75 ms` | **`21.54 ms`** (`-34%`, `7` BRIN bufs) / **`21.97 ms`** (`-15%`) | `22.49 ms` / `24.23 ms` | `25.94 ms` |
| **30d dense window (`309k` rows, 31% of table)** | `97.86 ms` (`Seq Scan`, `19,533` bufs) / `95.59 ms` (`20,420` bufs) | **`55.06 ms`** (`-44%`, `6,097` bufs = **3.2× less I/O**) / **`54.77 ms`** (`-43%`, `6,440` bufs) | `58.54 ms` / `57.91 ms` | Single-partition scan |
| **History p.1 (`ORDER BY stopped_at_ms DESC LIMIT 50`)** | **`0.10 ms`** (`0.15 ms` plan) | **`0.10 ms`** (`0.17 ms` plan, uses B-tree) | **`0.10 ms`** | `0.20 ms` (**`2.20 ms` plan**, `Merge Append` across 6 partitions) |
| **Single-row `findById` (`WHERE id = ?`)** | **`0.032 ms`** (`7` bufs) | **`0.033 ms`** (`7` bufs) | **`0.033 ms`** | `0.079 ms` (`0.23 ms` plan, **`20` bufs**, scans all 6 partitions) |

### 2.3 Why `BRIN` Must Be Opt-In: The Uncorrelated-Table Planner Regression (PG 16 & 17)

On a `100,000`-row `playback_history` table inserted in random timestamp order (`correlation = 0.007`), querying a narrow 15-day partial-month rollup boundary (~1.7% of rows):

| Configuration (`correlation = 0.007`) | Chosen PostgreSQL Plan | Estimated Cost | Execution Time |
|---|---|---:|---:|
| **Baseline (B-tree `idx_stopped_at` only)** | `Bitmap Heap Scan` (`idx_stopped_at`) | `1,025.26` | **`0.74 ms`** |
| **+ `BRIN (stopped_at_ms)` (`ppr=32`)** | **`Seq Scan` (98,295 rows filtered!)** | `2,434.00` | **`2.81 ms` (3.8× slower)** |
| **After `DROP INDEX idx_stopped_brin`** | `Bitmap Heap Scan` (`idx_stopped_at`) | `1,026.14` | **`0.69 ms`** |

**Root Cause:** In PostgreSQL's `indxpath.c` (`choose_bitmap_and`), candidate `Bitmap Index Scan` paths are compared by index-scan cost *before* `Bitmap Heap Scan` heap-recheck costs are added. Because a `BRIN` index scan has tiny index-only cost (`~10` vs. `~45` for B-tree), PostgreSQL prunes the `idx_playback_history_stopped_at` B-tree bitmap scan in favor of `BRIN`, then discovers the uncorrelated `BRIN` heap scan touches 100% of blocks (`cost > Seq Scan`), and falls back to a full-table **`Seq Scan`**. In Miru's 100k PostgreSQL latency test (`PostgresRepositoryIntegrationTest`), this regressed cold `getOverviewStats(admin, 365d)` from `< 15 ms` to `33.2 ms`.

**Mitigation:** Keep `DATABASE_PG_BRIN_ENABLED=false` by default, allow operators with chronologically correlated `>= 1M`-play deployments to opt in (`DATABASE_PG_BRIN_ENABLED=true`), automatically inspect `pg_stats.correlation` at startup to warn loudly if `|correlation| < 0.5`, and automatically drop `idx_playback_history_stopped_at_brin` online (`DROP INDEX CONCURRENTLY IF EXISTS`) if the operator reverts `DATABASE_PG_BRIN_ENABLED=false`.

---

## 3. Declarative Yearly Partitioning Evaluation & Opt-In Strategy

### 3.1 Why Not Default

At 1M plays across 5 years (`6` partitions):

- **Slower on common queries:** Unfiltered `LIMIT 50` history pagination incurred **14× higher planning time** (`2.20 ms` vs. `0.15 ms`) and `Merge Append` across all partitions; `findById` probed every partition's PK (`20` vs. `7` buffers, `2.5×` slower); and 30d/90d/365d range scans were slower than unpartitioned + `BRIN`.
- **Zero storage reduction:** Total size was `589 MB` vs. `591 MB` unpartitioned.
- **Schema & uniqueness contract trade-offs:** PostgreSQL requires every `PRIMARY KEY` and `UNIQUE` constraint on a partitioned table to include the partition key (`stopped_at_ms`):
  - `PRIMARY KEY (id)` -> `PRIMARY KEY (id, stopped_at_ms)`
  - `UNIQUE (external_import_key)` -> `UNIQUE (external_import_key, stopped_at_ms)`
  - `idx_playback_history_live_play` -> `(server_id, live_session_key, rating_key, stopped_at_ms)`
  - Global uniqueness across UTC year boundaries is no longer enforced by the database if a re-import changes `stopped_at_ms` across years, and live resume merges crossing `Dec 31 23:59 -> Jan 1 00:01 UTC` trigger cross-partition tuple movement.
- **Not rolling-update safe:** Converting an existing table to `PARTITION BY RANGE` requires a full table copy + swap, which cannot run as an online expand/contract Flyway migration.

### 3.2 Revisit Triggers & Opt-In Blueprint (`>= 5M–10M+` Plays)

Consider declarative yearly partitioning only when a PostgreSQL deployment exceeds **5M–10M+ plays** and hits one of:
1. **Retention/archival requirement:** Dropping multi-year old history via `ALTER TABLE playback_history DETACH PARTITION playback_history_y2021 CONCURRENTLY; DROP TABLE playback_history_y2021;` to avoid multi-minute `DELETE` + `VACUUM` bloat (followed by `stats_rollup_maintenance` to reconcile rollups).
2. **Active B-tree working set exceeds `shared_buffers`:** Isolating the current UTC year's B-trees (`playback_history_y<YYYY>`) keeps hot index pages cache-resident while historical year partitions stay cold on disk.

When opting into partitioning during a planned maintenance window (all Miru pods scaled to `0`):
- Create `playback_history_partitioned` with `PARTITION BY RANGE (stopped_at_ms)` and UTC yearly bounds (`EXTRACT(EPOCH FROM TIMESTAMPTZ '<YYYY>-01-01 00:00:00Z')::bigint * 1000`) plus a `DEFAULT` catch-all partition.
- Include `stopped_at_ms` in `PRIMARY KEY (id, stopped_at_ms)`, `UNIQUE (external_import_key, stopped_at_ms)`, and `idx_playback_history_live_play`, and mirror all V62 B-tree (and optional `BRIN`) indexes on the parent table so PostgreSQL attaches them to each yearly child partition.
- Copy rows in yearly chunks, swap table names in a single transaction, and schedule annual pre-creation of next year's partition before `Jan 1 UTC`.
