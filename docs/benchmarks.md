# Miru vs. Tautulli Performance Benchmarks

Reproducible side-by-side comparison of **Miru** (Kotlin 2.4 / Ktor 3 / JDK 25 `jlink` on Distroless, tested with both **SQLite** and **PostgreSQL 17**) against **Tautulli** (`v2.19.1`, Python / CherryPy, SQLite) on a shared **10,000-play** dataset under identical container CPU and memory limits (`2 vCPU`, `512 MiB` RAM).

> [!NOTE]
> All benchmarks were run on 2026-12-02 with the [`benchmarks/run.mjs`](../benchmarks/run.mjs) Docker + Playwright harness against `main` (`02485a1` plus frontend cold-load chunk consolidation, local `amd64` OCI digest `sha256:a052ed64c`), preparing for Release 1.8. Both apps were measured in the same run. Precompressed `.br`/`.gz` static assets, dynamic API `gzip`/`deflate` compression, and all security hardening controls were on, as by default. Results cover both where Miru wins clearly and the trade-offs: JVM memory vs Python, artwork cache misses, and SPA bootstrap vs server-rendered HTML.

> [!IMPORTANT]
> The query benchmarks repeat the same request 200 times after 20 warm-up requests (using UTC defaults). Miru keeps stats results (overview, user, heatmap, and client stats) in an in-memory cache that every write affecting them clears and that expires after 5 minutes. The measured stats requests are therefore served from memory, and their time is mostly HTTP handling, authentication, JSON encoding, and gzip. The first request after a play is recorded or history is imported is computed from the database again. History pagination and artwork are not part of this cache.

---

## Executive Summary

- **18× faster live UI updates with 6.7× less network traffic:** Miru's Plex WebSocket + Server-Sent Events (SSE) push pipeline updates the browser DOM in **529–533 ms** median (including Miru's intentional `500 ms` notification debounce window) over **1 long-lived SSE connection** carrying **9.6 KiB** in 30 seconds, compared to Tautulli's default 10-second polling interval (**9.5 s** DOM update, **3 requests / 64.7 KiB** over 30 s).
- **12×–147× lower p50 latency under concurrent API load:** Under 10 concurrent clients on 10,000 plays with API gzip active, **Miru + SQLite** serves paginated history in **3.59 ms p50 / 10.79 ms p99** (`2,391.6 req/s`, **14.7×** Tautulli's `162.2 req/s` and **12.1×** lower p50 than `43.49 ms`), `30d` overview stats in **2.94 ms p50** (`3,102.3 req/s`, **117×** Tautulli's `26.5 req/s` and **124×** lower p50 than `365.28 ms`), all-time stats in **7.27 ms p50** (`1,339.3 req/s`, **146×** Tautulli's `9.2 req/s` / `1,045.54 ms` p50), and combined user stats in **3.01 ms p50** (`3,077.9 req/s`, **2.4×–2.9×** lower p50 than Tautulli's separate watch-time and player endpoints). **Miru + PostgreSQL 17** matches SQLite closely across all stats workloads (`7.10 ms` all-time, `3.02 ms` user stats, `3.05 ms` 30d overview, `4.65 ms` history).
- **12.9% smaller cold-load transfer & 27% fewer requests (even with 6 Recently Watched posters):** Build-time Brotli (`.br`) and gzip (`.gz`) precompressed static assets plus client chunk consolidation keep Miru's uncached initial Dashboard load at **438.6 KiB across 38 requests** (including `113.0 KiB` across 6 Recently Watched poster thumbnails), versus Tautulli's **503.3 KiB across 52 requests**. Miru's in-memory `BoundedArtworkCache` serves repeated poster thumbnails at **0.36 ms p50 / 2,478.8 req/s** (`c=1`) and **0.93 ms p50 / 9,100.7 req/s** (`c=10`).
- **35% smaller unpacked image, about the same size compressed:** Using digest-pinned Google Distroless (`base-nossl-debian13:nonroot`), a trimmed 14-module JDK 25 `jlink` runtime, and precompressed web assets, Miru's image is **76.1 MiB** compressed / **192.9 MiB** unpacked (`linux/amd64`), against Tautulli's **72.8 MiB / 296.1 MiB**.
- **Faster cold startup & streaming migration:** Miru reaches `/readyz` healthy in **1.16 s** (SQLite) / **1.22 s** (PostgreSQL) vs **1.30 s** for Tautulli `/status`, and streams a 10,000-play Tautulli database via API (including full write-through analytics rollups) in **1.39 s** (SQLite) / **2.88 s** (PostgreSQL).
- **Trade-offs:** Tautulli keeps roughly **2× lower RAM** (**82–83 MiB** working set vs Miru's **172–192 MiB** JVM working set under `512 MiB` limits), a faster uncached artwork proxy miss (**1.13 ms** vs **1.96 ms** p50), and an earlier uncached first paint (**44 ms** FCP / **136 ms** LCP on server-rendered HTML vs **228 ms / 252 ms** for Miru's client SPA bootstrap).

---

## Test Environment & Methodology

| Parameter | Value |
| :--- | :--- |
| **Host Hardware** | Intel Core i9-14900K (32 CPUs), 62.5 GiB RAM, Linux `7.3.6-1-cachyos-custom` |
| **Docker Engine** | `29.10.1` (single isolated bridge network `miru-bench-net`) |
| **Container Limits** | `--cpus=2 --memory=512m` applied identically to Miru and Tautulli app containers (`postgres:17-alpine` alongside for PG tests) |
| **Miru Version** | `main` `02485a1` + frontend cold-load optimization (`miru:bench`, local `amd64` OCI `sha256:a052ed64c`, built from [`Dockerfile`](../Dockerfile): Distroless `base-nossl-debian13:nonroot`, 14-module Temurin JDK 25 `jlink`, `-XX:+UseCompactObjectHeaders`, G1GC periodic uncommit, `.br`/`.gz` precompressed web assets, Ktor `Compression` for JSON/text API) |
| **Tautulli Version** | `ghcr.io/tautulli/tautulli:latest` (`v2.19.1`, digest `sha256:96eaa1659...` amd64) |
| **Mock Plex Server** | Local Bun/Node content-negotiating JSON + Plex XML server with WebSocket `/:/websockets/notifications` and deterministic `300×450` PNG posters |
| **Dataset** | `10,000` plays across `365` days (`10` users, `300` movies/episodes, mixed Direct Play / Direct Stream / HW & SW Transcode) seeded into Tautulli SQLite and imported into Miru SQLite & PostgreSQL |
| **Auth & Security State** | Both Miru (`AUTH_MODE=local`, global CSP/security headers, rate limiting, library-section RBAC) and Tautulli (`http_password` + JWT session) ran with authentication enabled; API benchmarks used `X-Api-Key` (Miru) and `apikey=` (Tautulli); Playwright benchmarks used authenticated session cookies |

---

## 1. Resource Footprint & Container Image Size

Sampled at 1-second intervals for **30 seconds** starting 5 seconds after startup + 10k-play import (idle window, then immediately followed by **3 concurrent active streams**: 1 Direct Play, 1 Direct Stream, 1 HW Transcode).

| Workload / Metric | Miru (SQLite) | Miru (PostgreSQL 17) | Tautulli (SQLite) |
| :--- | :---: | :---: | :---: |
| **Image size — compressed (`linux/amd64`)** | `76.1 MiB` *(local OCI export)* | `76.1 MiB` *(+ PG 17)* | **`72.8 MiB`** |
| **Image size — uncompressed (`linux/amd64`)** | **`192.9 MiB`** | **`192.9 MiB`** *(+ PG 17)* | `296.1 MiB` |
| **Post-import 30s idle working set (median)** | `190.2 MiB` *(min `189.1 MiB`)* | `177.1 MiB` *(+ `65.9 MiB` PG)* | **`82.1 MiB`** |
| **Post-import 30s idle anon RSS (cgroup `anon`)** | `163.8 MiB` *(min `163.5 MiB`)* | `174.5 MiB` *(+ `19.5 MiB` PG)* | **`79.0 MiB`** |
| **Idle CPU % (median / mean)** | `0.11%` / `0.50%` | `0.11%` / `0.56%` | **`0.02%`** / **`0.15%`** |
| **Active 3-stream working set (median)** | `192.1 MiB` | `172.3 MiB` *(+ `66.8 MiB` PG)* | **`83.1 MiB`** |
| **Active 3-stream anon RSS (median)** | `166.1 MiB` | `170.0 MiB` *(+ `19.7 MiB` PG)* | **`80.0 MiB`** |
| **Active 3-stream CPU % (median / mean)** | `0.09%` / `0.77%` | `0.11%` / `0.76%` | **`0.02%`** / **`0.02%`** |

- **Takeaway:** Miru's image is **76.1 MiB compressed / 192.9 MiB unpacked** (`amd64`), staying **34.9% smaller unpacked** than Tautulli while adding multi-server support, Personal Wrapped & Timely Highlights, scheduled jobs, and timezone-aware analytics since 1.4. With G1 periodic heap uncommit (`-XX:G1PeriodicGCInterval=30000 -XX:G1PeriodicGCSystemLoadThreshold=0.0`), JDK 25 Compact Object Headers (`-XX:+UseCompactObjectHeaders`), and `MALLOC_ARENA_MAX=2`, Miru stays around `172–192 MiB` after import and under load, including in-memory stats and artwork caches. Python/CherryPy keeps roughly **2× lower RAM** (`82–83 MiB`).

---

## 2. Startup, Readiness & Tautulli Migration Speed

Measured across **5 cold `docker run` invocations** per configuration up to HTTP `200` on `/readyz` (Miru) or `/status` (Tautulli):

| Runtime / Configuration | Median | Min | Max |
| :--- | :---: | :---: | :---: |
| **Miru SQLite (10k-play DB)** | **`1,158.2 ms`** | `1,127.5 ms` | `1,229.3 ms` |
| **Miru SQLite (empty DB + Flyway migrations)** | `1,409.7 ms` | `1,273.6 ms` | `1,975.9 ms` |
| **Miru PostgreSQL 17 (10k-play DB, warm PG)** | **`1,217.6 ms`** | `1,156.8 ms` | `1,239.0 ms` |
| **Tautulli SQLite (10k-play DB)** | `1,300.7 ms` | `1,267.4 ms` | `1,340.5 ms` |

- **Tautulli 10,000-play migration import (`POST /api/v1/admin/imports/tautulli`)**, one run each:
  - **SQLite:** **`1,385.4 ms`** (`10,000` plays + `5` active users, `0` malformed rows, streamed in bounded `O(batchSize)` batches with write-through daily/monthly/yearly rollups)
  - **PostgreSQL 17:** **`2,878.3 ms`** (`10,000` plays + `5` active users, `0` malformed rows)

---

## 3. Real-Time Responsiveness

Measured over **5 trials each** for `start`, `pause`, and `stop` triggered by Mock Plex `PlaySessionStateNotification` WebSocket frames:

| Stage & Event | Miru (WS → SSE / DOM) | Tautulli (WS → SQLite / 10 s UI Poll) | Notes |
| :--- | :---: | :---: | :--- |
| **Backend WS reaction — `start` (median)** | `515.9 ms` *(SSE event)* | **`18.7 ms`** *(SQLite row)* | Miru applies an intentional `500 ms` debounce window (`SessionReconciler`) |
| **Backend WS reaction — `pause` (median)** | `515.2 ms` *(SSE event)* | **`17.5 ms`** *(SQLite row)* | ~14–16 ms Miru reconciliation + SSE overhead on top of the 500 ms debounce |
| **Backend WS reaction — `stop` (median)** | `514.0 ms` *(SSE event)* | **`17.0 ms`** *(SQLite row deleted)* | Both subscribe directly to Plex `/:/websockets/notifications` |
| **Browser UI DOM — `start` (median)** | **`532.5 ms`** | `9,511.8 ms` | **17.9× faster** in browser |
| **Browser UI DOM — `pause` (median)** | **`528.9 ms`** | `9,490.2 ms` | **17.9× faster** in browser |
| **Browser UI DOM — `stop` (median)** | **`530.9 ms`** | `9,496.5 ms` | **17.9× faster** in browser |

- **Architectural difference:** While Tautulli processes incoming Plex WebSocket frames quickly in Python (~`17–19 ms`), Tautulli's web dashboard does not maintain a server push channel and instead polls `/get_activity` on a default `10 s` timer (`HOME_REFRESH_INTERVAL = 10`). Miru debounces bursts for `500 ms` (`SessionReconciler.DEFAULT_DEBOUNCE_WINDOW`) and pushes updates immediately to connected browsers over unbuffered **SSE** (`Content-Encoding` excluded cleanly), yielding **~529–533 ms** end-to-end UI updates. Each session event is built and encoded once and shared by every connected browser.

---

## 4. Query & API Latency (10,000 Plays)

Each scenario ran **20 warm-up requests** followed by **200 measured requests** (or **20 unique keys** for artwork cache misses) at concurrency `1` and `10`. Benchmark HTTP clients send default `Accept-Encoding` headers, so JSON API responses above `1024 B` are gzip-compressed by Ktor `Compression` (whereas `image/*` artwork and SSE streams skip dynamic compression). Because the requests repeat, Miru's stats rows reflect its in-memory stats cache (see the note at the top).

### Single-Client (`c = 1`)

| Workload | Miru SQLite (p50 / p95 / p99) | Miru PostgreSQL (p50 / p95 / p99) | Tautulli SQLite (p50 / p95 / p99) | Throughput (req/s: SQLite / PG / Tautulli) |
| :--- | :---: | :---: | :---: | :---: |
| **History pagination** *(50 rows, p.1)* | **`2.59`** / `4.60` / `5.41` ms | `2.84` / `4.68` / `5.89` ms | `2.84` / `4.12` / `4.91` ms | **`365.1`** / `327.6` / `330.3` |
| **30d overview stats** | **`1.33`** / `1.99` / `2.87` ms | `1.40` / `2.40` / `3.24` ms | `27.60` / `28.78` / `41.80` ms | **`697.5`** / `633.0` / `35.6` |
| **All-time overview stats** *(10k plays)* | **`2.50`** / `3.42` / `4.78` ms | `2.81` / `4.45` / `5.87` ms | `76.18` / `91.44` / `93.16` ms | **`383.5`** / `331.0` / `12.8` |
| **User stats** *(Miru combined vs Tautulli split)* | **`1.28`** / `1.86` / `2.36` ms | `1.68` / `2.33` / `3.14` ms | `2.00` ms *(watch)* / `1.67` ms *(player)* | **`750.2`** / `584.7` / `463.5` & `581.2` |
| **Artwork proxy — cache miss** *(20 items)* | `1.96` / `2.62` / `13.85` ms | — | **`1.13`** / `2.14` / `2.32` ms | `383.0` / — / **`779.1`** |
| **Artwork proxy — cache hit** | **`0.36`** / `0.62` / `0.97` ms | — | `0.55` / `0.65` / `0.86` ms | **`2,478.8`** / — / `1,766.8` |

### Concurrent Load (`c = 10`)

| Workload | Miru SQLite (p50 / p95 / p99) | Miru PostgreSQL (p50 / p95 / p99) | Tautulli SQLite (p50 / p95 / p99) | Throughput (req/s: SQLite / PG / Tautulli) |
| :--- | :---: | :---: | :---: | :---: |
| **History pagination** *(50 rows, p.1)* | **`3.59`** / `6.56` / `10.79` ms | `4.65` / `8.62` / `15.55` ms | `43.49` / `61.90` / `1,114.97` ms | **`2,391.6`** / `1,882.2` / `162.2` |
| **30d overview stats** | **`2.94`** / `4.92` / `5.71` ms | `3.05` / `4.98` / `5.85` ms | `365.28` / `513.24` / `630.17` ms | **`3,102.3`** / `3,032.2` / `26.5` |
| **All-time overview stats** *(10k plays)* | `7.27` / `9.81` / `10.69` ms | **`7.10`** / `10.34` / `11.73` ms | `1,045.54` / `1,741.38` / `1,916.46` ms | **`1,339.3`** / `1,332.0` / `9.2` |
| **User stats** *(Miru combined vs Tautulli split)* | **`3.01`** / `5.04` / `6.04` ms | `3.02` / `5.05` / `6.03` ms | `7.11` ms *(watch)* / `8.60` ms *(player)* | **`3,077.9`** / `3,051.7` / `1,309.6` & `1,018.1` |
| **Artwork proxy — cache hit** | **`0.93`** / `2.24` / `3.38` ms | — | `27.93` / `42.72` / `51.47` ms | **`9,100.7`** / — / `391.4` |

- **Notes on user stats, caching & API gzip:** `/api/v1/users/{id}/stats?range=all` returns a single comprehensive analytics payload (`playsPerDay`, `topMovies`, `topShows`, `mostRewatched`, `decisionBreakdown`, `topPlatforms`, `topPlayerPlatforms`, `libraryBreakdown`, completion rate, and binge streak). Since trimming per-day hover media payloads to short ranges (`7d`/`30d`/`90d`), Miru's all-time overview and user stats payloads became much lighter to serialize and compress, cutting `c=10` p50 latency by **2.5×–3.4×** so Miru now outperforms Tautulli's narrower single-aspect user endpoints at both `c=1` and `c=10`. Clients requesting `Accept-Encoding: identity` bypass compression entirely.

### Progression Across Releases (`1.3.0` → `1.4` → `1.8`)

The same harness, measured against `1.3.0` (`d60a10f`, before Release 1.4 performance work), `1.4` (`d3a940a`), and `1.8` (`02485a1`). Miru p50 latency in ms:

| Workload | SQLite `c = 1` | SQLite `c = 10` | PostgreSQL `c = 1` | PostgreSQL `c = 10` |
| :--- | :---: | :---: | :---: | :---: |
| **History pagination** *(50 rows, p.1)* | `3.51 → 2.25 → 2.59` | `8.90 → 4.43 → 3.59` | `8.22 → 2.42 → 2.84` | `10.01 → 3.74 → 4.65` |
| **30d overview stats** | `10.29 → 1.22 → 1.33` | `30.66 → 2.79 → 2.94` | `10.16 → 1.22 → 1.40` | `14.92 → 2.69 → 3.05` |
| **All-time overview stats** | `36.59 → 6.30 → 2.50` | `132.05 → 23.16 → 7.27` | `30.00 → 6.21 → 2.81` | `74.78 → 24.40 → 7.10` |
| **User stats** | `15.90 → 3.33 → 1.28` | `49.70 → 8.48 → 3.01` | `11.78 → 2.96 → 1.68` | `19.79 → 7.40 → 3.02` |

- **What changed:** Release 1.4 added stop-time/media indexes (speeding up uncached history) and the in-memory `StatsResultCache`. Between 1.4 and 1.8, scoping daily media hover payloads to short ranges (`7d`/`30d`/`90d`) and moving long-range rollups to Rollups v3 cut all-time overview and user stats p50 latency by another **2.5×–3.4×** under concurrent load.

---

## 5. Frontend Load & Live Update Overhead

Measured in headless Playwright Chromium (`1440×900`, HTTP cache disabled, 5 cold loads per app):

| Metric | Miru (SvelteKit 3 / Svelte 5 SPA) | Tautulli (Mako + Bootstrap / jQuery) |
| :--- | :---: | :---: |
| **Static bundle (on disk, logical assets)** | `346.4 KiB` JS + `17.8 KiB` CSS gzipped (`411.5 KiB` across `51` files; `313.9 KiB` `.br` + `365.7 KiB` `.gz` precompressed siblings) | *Server-rendered HTML/static dir* |
| **Cold load requests (median)** | **`38`** | `52` |
| **Wire transfer size (median)** | **`438.6 KiB`** (`449,097 B` — precompressed `.br` + `113.0 KiB` across 6 Recently Watched posters) | `503.3 KiB` (`515,384 B` — gzip enabled) |
| **Script wire transfer (median)** | **`159.1 KiB`** (`162,947 B`, `16` scripts) | `183.8 KiB` (`188,191 B`) |
| **DOMContentLoaded (median)** | `154.1 ms` | **`74.4 ms`** |
| **First Contentful Paint — FCP (median)** | `228 ms` | **`44 ms`** |
| **Largest Contentful Paint — LCP (median)** | `252 ms` | **`136 ms`** |
| **30s live overhead (3 active streams)** | **`1` SSE connection / `9.6 KiB`** (`9,834 B` SSE frames) | `3` HTTP polling requests / `64.7 KiB` (`66,270 B`) |

- **Takeaway:** Serving build-time precompressed `.br` and `.gz` siblings directly in `StaticWebRoutes` (zero runtime compression CPU), lazy-loading closed overlays/sheets, and consolidating small client chunks keeps Miru's empty-cache initial load at **38 requests** (**27% fewer** than Tautulli's `52`) and **438.6 KiB** (**12.9% lighter over the wire** than Tautulli's `503.3 KiB`) — even after adding 6 Recently Watched poster thumbnails (`113.0 KiB`) to Live Activity. Excluding those 6 posters, Miru's shell + JS + CSS + fonts + API transfer is **325.6 KiB** (`11.4 KiB` smaller than 1.4's `337.0 KiB`). Tautulli's server-rendered HTML still delivers an earlier first paint (`44 ms` FCP / `136 ms` LCP vs `228 ms` / `252 ms` SPA bootstrap), after which Miru's persistent SSE stream replaces repeated polling and cuts 30-second live monitoring traffic by **6.7×**.
