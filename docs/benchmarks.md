# Miru vs. Tautulli vs. Tracearr Performance Benchmarks

Reproducible side-by-side comparison of **Miru** (Kotlin 2.4 / Ktor 3 / JDK 25 `jlink` on Distroless, tested with both **SQLite** and **PostgreSQL 17**), **Tautulli** (`v2.19.1`, Python / CherryPy, SQLite), and **Tracearr** (`v3.3.0`, Node.js / Fastify, TimescaleDB PG 18 + Redis 8) on a shared **10,000-play** dataset under identical app container CPU and memory limits (`2 vCPU`, `512 MiB` RAM).

> [!NOTE]
> All benchmarks were run on 2026-12-06 with the modular [`benchmarks/run.mjs`](../benchmarks/run.mjs) Docker + Playwright harness against Miru `main` (`9787309`, local `amd64` OCI digest `sha256:77095d8d8`), Tautulli `v2.19.1` (`sha256:96eaa1659`), and Tracearr `v3.3.0` (`sha256:96ad2b887` + `timescale/timescaledb-ha:pg18.4-ts2.29.1` + `redis:8-alpine`). All four targets were measured in the same run on the same deterministic 10,000-play / 10-user dataset. Precompressed `.br`/`.gz` static assets, API `gzip` compression (`GZIP_ENABLED=true` enabled on Tracearr for fair direct-access parity), and authentication were enabled on all targets.

> [!IMPORTANT]
> **Uncached vs. cached transparency:** This suite measures **both** uncached database computation (`c=1`, explicitly invalidating Miru's `StatsResultCache` before every trial and varying timezones to bypass Tracearr's Redis dashboard cache) **and** warm repeated load (`c=1` and `c=10`, 200 requests after 20 warm-up requests). History pagination (page 1, deep page 20, and filtered search) and artwork cache misses are **always uncached** across every target.

---

## Executive Summary

- **11×–25× smaller container footprint & 3.2×–4.4× less stack RAM than Tracearr:** Miru's Distroless image is **76.9 MiB** compressed / **194.8 MiB** unpacked (`amd64`), compared to Tautulli's **72.8 MiB / 296.1 MiB** and Tracearr's **862.6 MiB / 2,358.6 MiB** app image (**1,444.5 MiB / 4,927.1 MiB** full stack with TimescaleDB + Redis). At idle and under 3 active streams, Miru uses **196–199 MiB** (SQLite) or **255–257 MiB** full stack (PostgreSQL 17), versus **812–883 MiB** full stack for Tracearr and **109–110 MiB** for Tautulli.
- **5×–26× higher concurrent history throughput than Tracearr & Tautulli (all uncached):** Under `c=10` concurrency on 10,000 plays, Miru SQLite serves page-1 history at **4.11 ms p50 (`2,223 req/s`)** and deep page-20 history at **3.62 ms p50 (`2,516 req/s`)** — **5.3×–5.5×** Tracearr's cursor-paginated `416–461 req/s` (`21.2–23.0 ms`) and **12.7×–25.8×** Tautulli's `97–175 req/s` (`45.4–92.8 ms`). On filtered movie search (`mediaType=movie` + title substring), Miru PG hits **`1,219 req/s` (`7.45 ms`)** vs Tracearr's `430 req/s` (`22.43 ms`) and Tautulli's `26.8 req/s` (`378.5 ms`).
- **Fastest uncached all-time & user analytics, and 7,000+ req/s warm stats:** Even with its stats cache forcibly invalidated before every single request, Miru SQLite computes all-time overview stats in **2.18 ms p50** (Miru PG **3.03 ms**) via Rollups v3 — **7.8× faster** than Tracearr (`17.04 ms` `top-content` + `11.50 ms` `plays`) and **35.8× faster** than Tautulli (`78.08 ms`). Uncached user stats take **4.00 ms** (SQLite) / **4.84 ms** (PG) vs Tracearr's **9.18 ms**. Under warm `c=10` load, Miru serves **3,477–7,120 req/s** (`1.20–2.53 ms` p50).
- **3.0× lighter frontend cold-load & 9.2× smaller JS bundle than Tracearr:** Miru's Svelte 5 PWA ships **418.3 KiB** gzipped JS (`19.9 KiB` CSS) vs Tracearr's **3,844.7 KiB** JS (`78.5 KiB` CSS), transferring **453.5 KiB** uncached on initial Dashboard load (`252 ms` LCP) vs Tautulli's **499.4 KiB** (`196 ms` LCP) and Tracearr's **1,360.1 KiB** (`316 ms` LCP, `1,184.8 KiB` scripts).
- **Fastest cold startup & 10k-play migration:** Miru reaches `/readyz` in **1.09 s** (SQLite) / **1.20 s** (PG 17) vs **1.29 s** for Tautulli and **1.78 s** for Tracearr (`/api/v1/setup/status` readiness), and imports a 10,000-play Tautulli database in **1.41 s** (SQLite) / **2.74 s** (PG) vs **8.29 s** for Tracearr.
- **Honest trade-offs:**
  - **Lowest RAM & fastest first paint:** Tautulli uses roughly half Miru's RAM (**109–110 MiB**) and paints earlier on cold load (**52 ms FCP / 196 ms LCP**) via server-rendered HTML.
  - **Lowest live start/stop DOM latency & live wire bytes:** Tracearr's Plex SSE → Socket.io pipeline has no debounce window, updating the browser DOM in **33.9 ms** (`start`) and **31.3 ms** (`stop`) with **4.1 KiB** over 30 s (vs Miru's intentional `500 ms` burst debounce at **516–527 ms** / **9.6 KiB** SSE, though Tracearr's `pause` DOM settled at **2.03 s**).
  - **Uncached 30d stats:** Miru's uncached `30d` overview (`22.2 ms` PG / `35.9 ms` SQLite) includes per-day hover media lists, making it slower on a cold miss than Tracearr's narrower `top-content` (`17.5 ms`) or `plays` (`10.6 ms`) endpoints.
  - **Artwork re-encoding:** Tracearr re-encodes proxied posters to WebP (`4.9 KiB` vs `18.4 KiB` PNG), trading slower cache misses (**8.43 ms** vs Miru's **2.09 ms**) for smaller cached transfers at matching `c=10` hit speed (**0.72 ms** vs Miru's **0.78 ms**).

---

## Test Environment & Methodology

| Parameter | Value |
| :--- | :--- |
| **Host Hardware** | Intel Core i9-14900K (32 CPUs), 62.5 GiB RAM, Linux `7.3.6-1-cachyos-custom` |
| **Docker Engine** | `29.10.1` (isolated bridge network `miru-bench-net`) |
| **Container Limits** | `--cpus=2 --memory=512m` applied identically to every app container (`miru-sqlite`, `miru-pg`, `tautulli-bench`, `tracearr-bench`); database/cache companions (`postgres:17-alpine`, `timescale/timescaledb-ha:pg18.4-ts2.29.1`, `redis:8-alpine`) run alongside and are summed into **full stack** totals |
| **Miru Version** | `main` `9787309` (`miru:bench`, local `amd64` OCI `sha256:77095d8d8`, Distroless `base-nossl-debian13:nonroot`, 14-module Temurin JDK 25 `jlink`, `-XX:+UseCompactObjectHeaders`, G1GC periodic uncommit, `.br`/`.gz` precompressed web assets, Ktor `Compression`) |
| **Tautulli Version** | `ghcr.io/tautulli/tautulli:latest` (`v2.19.1`, `amd64` digest `sha256:96eaa1659`) |
| **Tracearr Version** | `ghcr.io/connorgallopo/tracearr:latest` (`v3.3.0`, `amd64` digest `sha256:96ad2b887`) + `timescale/timescaledb-ha:pg18.4-ts2.29.1` + `redis:8-alpine`, `GZIP_ENABLED=true` |
| **Mock Plex Server** | Local Bun server serving JSON (Miru/Tracearr) & XML (Tautulli), Plex WebSocket `/:/websockets/notifications` (Miru/Tautulli), Plex EventSource SSE `/:/eventsource/notifications` (Tracearr), isolated mock `https://plex.tv` TLS for Tracearr user sync, and deterministic `300×450` PNG posters (`18.4 KiB`) |
| **Dataset** | `10,000` plays across `365` days (`10` users, `300` movies/episodes, mixed Direct Play / Direct Stream / HW & SW Transcode) seeded into Tautulli SQLite and imported (`10,000` new, `0` skipped) into Miru SQLite, Miru PostgreSQL 17, and Tracearr |
| **Auth & Compression** | Authentication enabled on all targets (`X-Api-Key` / `miru_session` for Miru, `apikey=` / JWT cookie for Tautulli, Better Auth session cookie for Tracearr). HTTP benchmarks use keep-alive clients sending `Accept-Encoding: gzip, deflate, br` and record both wire and decoded bytes. Tracearr's 1,000 req/min rate limiter is respected via pre-flight window waits (never bypassed). |

---

## 1. Image Footprint & Resource Usage

Sampled at 1-second intervals for **30 seconds** starting 5 seconds after 10k-play import (idle), followed immediately by **3 concurrent active streams** (1 Direct Play, 1 Direct Stream, 1 HW Transcode):

| Workload / Metric | Miru (SQLite) | Miru (PostgreSQL 17) | Tautulli (SQLite) | Tracearr (TimescaleDB + Redis) |
| :--- | :---: | :---: | :---: | :---: |
| **App image — compressed (`amd64`)** | `76.9 MiB` | `76.9 MiB` | **`72.8 MiB`** | `862.6 MiB` |
| **App image — unpacked (`amd64`)** | **`194.8 MiB`** | **`194.8 MiB`** | `296.1 MiB` | `2,358.6 MiB` |
| **Full stack image — compressed (`amd64`)** | `76.9 MiB` | `188.8 MiB` *(+ `111.9` PG)* | **`72.8 MiB`** | `1,444.5 MiB` *(+ `538.5` TS + `43.3` Redis)* |
| **Full stack image — unpacked (`amd64`)** | **`194.8 MiB`** | `599.2 MiB` *(+ `404.4` PG)* | `296.1 MiB` | `4,927.1 MiB` *(+ `2,393.6` TS + `174.8` Redis)* |
| **Idle 30s working set — app (median)** | `199.3 MiB` | `184.0 MiB` | **`109.4 MiB`** | `243.6 MiB` |
| **Idle 30s working set — full stack (median)** | `199.3 MiB` | `255.1 MiB` *(+ `71.1` PG)* | **`109.4 MiB`** | `883.3 MiB` *(+ `631.3` TS + `8.4` Redis)* |
| **Idle 30s anon RSS — app / stack** | `175.0 MiB` | `181.4` / `206.4 MiB` | **`106.3 MiB`** | `230.8` / `291.7 MiB` |
| **Idle CPU % — app (median / mean)** | `0.11%` / `0.66%` | `0.13%` / `0.62%` | **`0.02%`** / **`0.13%`** | `0.12%` / `0.49%` |
| **Active 3-stream working set — app / stack** | `196.4 MiB` | `184.8` / `256.8 MiB` | **`110.3 MiB`** | `195.0` / `812.1 MiB` *(+ `608.7` TS + `8.5` Redis)* |
| **Active 3-stream anon RSS — app / stack** | `172.3 MiB` | `182.3` / `208.1 MiB` | **`107.3 MiB`** | `183.0` / `221.4 MiB` |
| **Active 3-stream CPU % — app (median / mean)** | `0.11%` / `0.61%` | `0.11%` / `0.65%` | **`0.02%`** / **`0.14%`** | `0.11%` / `0.47%` |

- **Takeaway:** Miru's single-container SQLite stack is **18.8× smaller compressed / 25.3× smaller unpacked** than Tracearr's required TimescaleDB + Redis stack and uses **4.1×–4.4× less working-set RAM** (`196–199 MiB` vs `812–883 MiB`). Even with PostgreSQL 17, Miru's full stack stays at **255–257 MiB** (less than a third of Tracearr's stack). Tautulli remains the lowest-RAM option at **109–110 MiB**.

---

## 2. Cold Startup & 10,000-Play Tautulli Migration Speed

Cold startup measured across **5 `docker run` trials** per target up to HTTP `200` readiness (`/readyz` for Miru, `/status` for Tautulli, `/api/v1/setup/status` for Tracearr — Tracearr's `/health` returns `200` during its startup maintenance gate before DB/Redis readiness):

| Target / Configuration | Cold Start Median | Min | Max | 10k-Play Tautulli Import |
| :--- | :---: | :---: | :---: | :---: |
| **Miru SQLite (10k-play DB)** | **`1,092.6 ms`** | `1,029.6 ms` | `1,114.7 ms` | **`1,411.1 ms`** *(direct SQLite stream)* |
| **Miru SQLite (empty DB + Flyway)** | `1,244.4 ms` | `1,217.2 ms` | `1,311.2 ms` | — |
| **Miru PostgreSQL 17 (10k DB, warm PG)** | `1,204.0 ms` | `1,164.2 ms` | `1,229.5 ms` | `2,741.9 ms` *(direct SQLite stream)* |
| **Tautulli SQLite (10k-play DB)** | `1,287.4 ms` | `1,273.3 ms` | `1,303.7 ms` | — *(source DB)* |
| **Tracearr (10k DB, warm TS + Redis)** | `1,783.6 ms` | `1,739.5 ms` | `1,833.9 ms` | `8,291.1 ms` *(via Tautulli HTTP API)* |

- **Takeaway:** Miru boots faster than both Tautulli and Tracearr, and imports 10,000 plays **5.9× faster** on SQLite (**3.0× faster** on PostgreSQL) than Tracearr's HTTP-API importer, with `0` skipped or malformed rows across all targets.

---

## 3. Real-Time Responsiveness

Measured over **5 trials each** for `start`, `pause`, and `stop` triggered by Mock Plex `PlaySessionStateNotification` frames (broadcast simultaneously over Plex WebSocket for Miru/Tautulli and Plex EventSource SSE for Tracearr):

| Stage & Event (median) | Miru (WS → SSE / DOM) | Tautulli (WS → SQLite / 10s Poll) | Tracearr (SSE → Socket.io / DOM) |
| :--- | :---: | :---: | :---: |
| **Backend reaction — `start`** | `518.05 ms` *(SSE event)* | `17.41 ms` *(SQLite row)* | **`14.29 ms`** *(Socket.io event)* |
| **Backend reaction — `pause`** | `512.24 ms` *(SSE event)* | `16.91 ms` *(SQLite row)* | **`11.98 ms`** *(Socket.io event)* |
| **Backend reaction — `stop`** | `510.65 ms` *(SSE event)* | `16.39 ms` *(SQLite delete)* | **`10.03 ms`** *(Socket.io event)* |
| **Browser UI DOM — `start`** | `527.35 ms` | `9.51 s` | **`33.85 ms`** |
| **Browser UI DOM — `pause`** | **`515.74 ms`** | `9.49 s` | `2.03 s` |
| **Browser UI DOM — `stop`** | `516.38 ms` | `9.50 s` | **`31.33 ms`** |

- **Architectural comparison:**
  - **Tracearr** forwards Plex SSE events immediately over Socket.io with no debounce, delivering **~31–34 ms** `start`/`stop` DOM updates (though `pause` UI badge updates took **2.03 s** in Playwright despite `11.98 ms` Socket.io delivery).
  - **Miru** intentionally applies a `500 ms` burst debounce window (`SessionReconciler.DEFAULT_DEBOUNCE_WINDOW`) to coalesce noisy seek/buffer storms before pushing shared pre-encoded SSE frames, yielding consistent **516–527 ms** end-to-end updates across all three transitions (~`10–18 ms` of real overhead above the debounce) — **18× faster** than Tautulli's `10 s` poll.
  - **Tautulli** ingests Plex WS frames quickly (`16–17 ms` to SQLite) but relies on a `10 s` browser polling loop (`~9.5 s` DOM latency).

---

## 4. Query & API Latency (10,000 Plays)

### Uncached / Cold DB Computation (`c = 1`)

Every row below executes real database computation (no cache hits): Miru's stats rows invalidate `StatsResultCache` before every trial (20 trials), Tracearr's dashboard row varies IANA timezones to miss Redis (20 trials), and all history + Tracearr `top-content`/`plays`/`user` + Tautulli endpoints query their database directly.

| Workload (p50 / p95 / p99) | Miru SQLite | Miru PostgreSQL 17 | Tautulli SQLite | Tracearr (TimescaleDB) |
| :--- | :---: | :---: | :---: | :---: |
| **History p.1** *(50 rows)* | **`2.27`** / `3.69` / `5.31 ms` | `2.74` / `5.23` / `6.79 ms` | `2.85` / `3.52` / `4.71 ms` | `8.07` / `11.58` / `15.37 ms` |
| **History deep p.20** *(offset 950 / cursor)* | **`2.52`** / `3.80` / `5.29 ms` | `2.67` / `9.94` / `10.61 ms` | `7.83` / `8.45` / `8.71 ms` | `8.13` / `10.33` / `11.17 ms` *(cursor)* |
| **History filtered** *(movies + search)* | **`3.91`** / `5.22` / `6.73 ms` | `5.05` / `6.86` / `8.76 ms` | `16.07` / `16.45` / `16.68 ms` | `9.60` / `10.85` / `12.73 ms` |
| **30d overview stats (uncached)** | `35.88` / `45.65` / `46.95 ms` | `22.16` / `33.14` / `36.84 ms` | `78.89` / `94.63` / `98.03 ms` | `17.48 ms` *(top)* / **`10.59 ms`** *(plays)* |
| **All-time overview stats (uncached)** | **`2.18`** / `4.03` / `5.19 ms` | `3.03` / `4.11` / `4.52 ms` | `78.08` / `94.01` / `95.52 ms` | `17.04 ms` *(top)* / `11.50 ms` *(plays)* |
| **User stats (uncached)** | **`4.00`** / `5.69` / `5.94 ms` | `4.84` / `8.00` / `8.24 ms` | `1.91 ms` *(watch)* / `1.37 ms` *(player)* | `9.18` / `10.32` / `11.26 ms` |
| **Dashboard summary (Redis miss)** | — | — | — | `1.86` / `2.55` / `2.80 ms` |
| **Artwork proxy — cache miss** *(20 items)* | **`2.09`** / `4.19` / `13.68 ms` | — | `2.15` / `3.81` / `4.37 ms` | `8.43` / `9.31` / `9.60 ms` *(sharp WebP)* |

### Warm / Repeated Single-Client (`c = 1`)

20 warm-up + 200 measured requests (`Miru` stats served from `StatsResultCache`, `Tracearr` `/stats/dashboard` served from Redis; all history and remaining Tracearr/Tautulli endpoints hit DB):

| Workload (`c = 1`, p50 / p99 & req/s) | Miru SQLite | Miru PostgreSQL 17 | Tautulli SQLite | Tracearr |
| :--- | :---: | :---: | :---: | :---: |
| **30d overview stats** | `1.11` / `2.69 ms` (`828 req/s`) | **`1.03`** / `1.76 ms` (`913 req/s`) | `78.89` / `98.03 ms` (`12.4 req/s`) | `17.48 ms` (`57 req/s`, *top*) / `10.59 ms` (`94 req/s`, *plays*) |
| **All-time overview stats** | **`0.48`** / `1.60 ms` (`1,871 req/s`) | `0.60` / `1.49 ms` (`1,535 req/s`) | `78.08` / `95.52 ms` (`12.5 req/s`) | `17.04 ms` (`58 req/s`, *top*) / `11.50 ms` (`86 req/s`, *plays*) |
| **User stats** | **`0.56`** / `1.31 ms` (`1,674 req/s`) | `0.68` / `1.41 ms` (`1,440 req/s`) | `1.91 ms` (`442`) / `1.37 ms` (`571`) | `9.18` / `11.26 ms` (`110 req/s`) |
| **Dashboard summary (Redis hit)** | — | — | — | `0.70` / `1.38 ms` (`1,267 req/s`) |
| **Artwork proxy — cache hit** | `0.41` / `0.68 ms` (`2,267 req/s`) | — | `0.54` / `0.65 ms` (`1,818 req/s`) | **`0.17`** / `0.45 ms` (`5,560 req/s`) |

### Concurrent Load (`c = 10`)

| Workload (`c = 10`, p50 / p99 & req/s) | Miru SQLite | Miru PostgreSQL 17 | Tautulli SQLite | Tracearr |
| :--- | :---: | :---: | :---: | :---: |
| **History p.1** *(50 rows, uncached)* | **`4.11`** / `9.22 ms` (**`2,223 req/s`**) | `4.99` / `12.77 ms` (`1,752 req/s`) | `45.38` / `65.16 ms` (`175 req/s`) | `23.01` / `38.96 ms` (`416 req/s`) |
| **History deep p.20** *(uncached)* | **`3.62`** / `6.81 ms` (**`2,516 req/s`**) | `4.22` / `11.06 ms` (`1,957 req/s`) | `92.84` / `235.93 ms` (`97 req/s`) | `21.20` / `31.19 ms` (`461 req/s`) *(cursor)* |
| **History filtered** *(uncached)* | `9.35` / `13.78 ms` (`1,026 req/s`) | **`7.45`** / `15.38 ms` (**`1,219 req/s`**) | `378.46` / `1,452.7 ms` (`27 req/s`) | `22.43` / `33.73 ms` (`430 req/s`) |
| **30d stats** | `2.53` / `6.09 ms` (`3,477 req/s`) | **`2.42`** / `5.16 ms` (**`3,806 req/s`**) | `884.86` / `1,476.2 ms` (`11 req/s`) | `22.53 ms` (`423 req/s`, *top*) / `13.06 ms` (`728 req/s`, *plays*) |
| **All-time stats** | **`1.20`** / `3.05 ms` (`7,062 req/s`) | `1.29` / `2.72 ms` (**`7,120 req/s`**) | `996.66` / `1,607.4 ms` (`9.8 req/s`) | `21.85 ms` (`434 req/s`, *top*) / `13.31 ms` (`711 req/s`, *plays*) |
| **User stats** | `1.44` / `5.24 ms` (`5,813 req/s`) | **`1.28`** / `3.24 ms` (**`6,876 req/s`**) | `6.16 ms` (`198`) / `4.82 ms` (`193`) | `22.55` / `76.55 ms` (`382 req/s`) |
| **Dashboard summary (Redis hit)** | — | — | — | `4.75` / `7.83 ms` (`2,077 req/s`) |
| **Artwork proxy — cache hit** | `0.78` / `1.50 ms` (`12,079 req/s`) | — | `5.31` / `1,041.9 ms` (`191 req/s`) | **`0.72`** / `1.94 ms` (**`12,260 req/s`**) |

### Wire Payload Sizes (`c = 1` Average Wire Bytes)

| Workload | Miru SQLite | Tautulli | Tracearr |
| :--- | :---: | :---: | :---: |
| **History p.1 (50 rows)** | `4.7 KiB` *(gzip)* | `4.9 KiB` *(gzip)* | `6.7 KiB` *(gzip)* |
| **30d stats** | `5.9 KiB` *(gzip, full overview)* | `3.6 KiB` *(gzip)* | `596 B` *(top-content)* + `197 B` *(plays)* |
| **All-time stats** | `2.6 KiB` *(gzip, full overview)* | `3.6 KiB` *(gzip)* | `596 B` *(top-content)* + `198 B` *(plays)* |
| **User stats** | `1.6 KiB` *(gzip, combined)* | `154 B` *(watch)* + `292 B` *(player)* | `1.1 KiB` *(gzip, combined)* |
| **Artwork cache hit** | `18.4 KiB` *(PNG)* | `18.4 KiB` *(PNG)* | `4.9 KiB` *(WebP)* |

---

## 5. Frontend Load & 30s Live Update Overhead

Measured in headless Playwright Chromium (`1440×900`, HTTP cache disabled, 5 cold loads per app; live overhead tracks both HTTP and CDP WebSocket frames over 30 s with 3 active streams):

| Metric (median) | Miru (Svelte 5 SPA) | Tautulli (Mako / jQuery) | Tracearr (React SPA) |
| :--- | :---: | :---: | :---: |
| **Static bundle on disk (gzipped)** | **`418.3 KiB` JS + `19.9 KiB` CSS** (`55` files; `374.0 KiB` `.br` precompressed) | *Server-rendered HTML/static* | `3,844.7 KiB` JS + `78.5 KiB` CSS (`1,361` files) |
| **Cold load requests** | `39` | `52` | **`28`** |
| **Cold load wire transfer** | **`453.5 KiB`** *(precompressed `.br` + 6 posters)* | `499.4 KiB` *(gzip)* | `1,360.1 KiB` *(gzip)* |
| **Script wire transfer** | **`171.7 KiB`** | `183.8 KiB` | `1,184.8 KiB` |
| **DOMContentLoaded** | `148.2 ms` | **`67.4 ms`** | `206.1 ms` |
| **First Contentful Paint (FCP)** | `228 ms` | **`52 ms`** | `224 ms` |
| **Largest Contentful Paint (LCP)** | `252 ms` | **`196 ms`** | `316 ms` |
| **30s live overhead (3 streams)** | `1` SSE connection / `9.6 KiB` | `3` HTTP polls / `64.8 KiB` | **`4` HTTP + `2` WS frames / `4.1 KiB`** |

- **Takeaway:** Miru's Svelte 5 PWA delivers a **3.0× lighter cold load** (`453.5 KiB` vs `1,360.1 KiB`), **6.9× less initial JavaScript** (`171.7 KiB` vs `1,184.8 KiB`), and **20% faster LCP** (`252 ms` vs `316 ms`) than Tracearr's React SPA, while beating Tautulli on total cold transfer (`453.5 KiB` vs `499.4 KiB`) and cutting 30-second live monitoring traffic by **6.7×** compared to Tautulli's polling.

---

## Reproducing & Comparing Locally

```sh
# Full 4-target comparison (Miru SQLite + Miru PG + Tautulli + Tracearr)
bun benchmarks/run.mjs --markdown-out=/tmp/bench-report.md

# Selective target / suite runs
bun benchmarks/run.mjs --targets=miru-sqlite,tracearr --suites=queries,realtime --skip-build

# Render Markdown comparison or diff two runs for regression tracking
bun benchmarks/compare.mjs /tmp/miru-bench-results.json
bun benchmarks/compare.mjs --diff baseline.json current.json
```

See [`benchmarks/README.md`](../benchmarks/README.md) for all CLI flags and prerequisites.
