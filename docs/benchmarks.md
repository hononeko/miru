# Miru vs. Tautulli vs. Tracearr Performance Benchmarks

Reproducible side-by-side comparison of **Miru** (Kotlin 2.4 / Ktor 3 / JDK 25 `jlink` + native Rust `libmiru_img.so` on Distroless, tested with both **SQLite** and **PostgreSQL 17**), **Tautulli** (`v2.19.1`, Python / CherryPy, SQLite), and **Tracearr** (`v3.3.0`, Node.js / Fastify, TimescaleDB PG 18 + Redis 8) on a shared **10,000-play** dataset under identical app container CPU and memory limits (`2 vCPU`, `512 MiB` RAM).

> [!NOTE]
> All benchmarks were run on 2026-12-07 with the modular [`benchmarks/run.mjs`](../benchmarks/run.mjs) Docker + Playwright harness against Miru `main` (`fa9a31bb`, local `amd64` OCI digest `sha256:5c2f875df`), Tautulli `v2.19.1` (`sha256:96eaa1659`), and Tracearr `v3.3.0` (`sha256:96ad2b887` + `timescale/timescaledb-ha:pg18.4-ts2.29.1` + `redis:8-alpine`). All four targets were measured in the same run on the same deterministic 10,000-play / 10-user dataset. Precompressed `.br`/`.gz` static assets, API `gzip` compression (`GZIP_ENABLED=true` enabled on Tracearr for fair direct-access parity), and authentication were enabled on all targets.

> [!IMPORTANT]
> **Uncached vs. cached transparency:** This suite measures **both** uncached database computation (`c=1`, explicitly invalidating Miru's `StatsResultCache` before every trial and varying timezones to bypass Tracearr's Redis dashboard cache) **and** warm repeated load (`c=1` and `c=10`, 200 requests after 20 warm-up requests). History pagination (page 1, deep page 20, and filtered search) and artwork cache misses are **always uncached** across every target.

---

## Executive Summary

- **11×–25× smaller container footprint & 3.2×–4.2× less stack RAM than Tracearr:** Miru's Distroless image (including the native Rust `libmiru_img.so` image transcoder) is **78.7 MiB** compressed / **200.4 MiB** unpacked (`amd64`), compared to Tautulli's **72.8 MiB / 296.1 MiB** and Tracearr's **862.6 MiB / 2,358.6 MiB** app image (**1,444.5 MiB / 4,927.1 MiB** full stack with TimescaleDB + Redis). At idle and under 3 active streams, Miru uses **205.5–206.0 MiB** (SQLite) or **261.3–274.4 MiB** full stack (PostgreSQL 17), versus **827.6–871.3 MiB** full stack for Tracearr and **109.3–110.3 MiB** for Tautulli.
- **6×–25× higher concurrent history throughput than Tracearr & Tautulli (all uncached):** Under `c=10` concurrency on 10,000 plays, Miru SQLite serves page-1 history at **3.71 ms p50 (`2,467 req/s`)** and deep page-20 history at **3.56 ms p50 (`2,608 req/s`)** — **6.3×–6.5×** Tracearr's cursor-paginated `379–414 req/s` (`24.1–25.6 ms`) and **14.0×–25.5×** Tautulli's `102–176 req/s` (`39.9–76.6 ms`). On filtered movie search (`mediaType=movie` + title substring), Miru SQLite hits **`1,363 req/s` (`7.10 ms`)** and Miru PG hits **`1,184 req/s` (`7.18 ms`)** vs Tracearr's `367 req/s` (`26.05 ms`) and Tautulli's `26.6 req/s` (`379.9 ms`).
- **Fastest uncached all-time & user analytics, and 8,000+ req/s warm stats:** Even with its stats cache forcibly invalidated before every single request, Miru SQLite computes all-time overview stats in **2.15 ms p50** (Miru PG **2.75 ms**) via Rollups v3 — **7.9× faster** than Tracearr (`16.97 ms` `top-content` + `11.97 ms` `plays`) and **37.8× faster** than Tautulli (`81.37 ms`). Uncached user stats take **3.33 ms** (SQLite) / **3.90 ms** (PG) vs Tracearr's **9.52 ms**. Under warm `c=10` load, Miru serves **3,609–8,352 req/s** (`1.05–2.51 ms` p50).
- **Fastest artwork proxy cache hit (`17,525 req/s`) & 3.1× faster local transcoding than Tracearr:** Miru's tiered L1/L2 artwork cache + native Rust `libmiru_img.so` transcoder serves cache hits at **0.42 ms p50 (`17,525 req/s`)** under `c=10` concurrency (vs Tracearr `0.71 ms` / `11,601 req/s` and Tautulli `4.55 ms` / `195 req/s`) and handles cache-miss transcoding in **3.11 ms** vs Tracearr's **9.70 ms** (`sharp`).
- **Lightest frontend cold load (`366.4 KiB`) & fastest LCP (`120 ms`):** Miru's Svelte 5 PWA ships **433.1 KiB** gzipped JS (`20.2 KiB` CSS) vs Tracearr's **3,844.7 KiB** JS (`78.5 KiB` CSS, **8.9× larger**), transferring **366.4 KiB** uncached on initial Dashboard load (**`120 ms` LCP**, **`17.7 ms` DCL**) — **3.7× lighter** and **2.7× faster LCP** than Tracearr (`1,360.1 KiB` / `324 ms` LCP) and **33% faster LCP** than Tautulli's server-rendered HTML (`499.4 KiB` / `180 ms` LCP).
- **Fastest cold startup & sub-second 10k-play migration:** Miru reaches `/readyz` in **1.11 s** (SQLite) / **1.20 s** (PG 17) vs **1.30 s** for Tautulli and **1.78 s** for Tracearr (`/api/v1/setup/status` readiness), and imports a 10,000-play Tautulli database in **936.5 ms** (SQLite) / **2.16 s** (PG) vs **8.58 s** for Tracearr (**9.2× faster** on SQLite).
- **Honest trade-offs:**
  - **Lowest RAM & earliest FCP:** Tautulli uses roughly half Miru's RAM (**109–110 MiB**) and paints initial text earlier (**40 ms FCP** vs Miru's **96 ms FCP**), though Miru finishes Largest Contentful Paint faster (**120 ms** vs **180 ms**).
  - **Lowest live start/stop DOM latency & live wire bytes:** Tracearr's Plex SSE → Socket.io pipeline has no debounce window, updating the browser DOM in **47.0 ms** (`start`) and **36.7 ms** (`stop`) with **4.2 KiB** over 30 s (vs Miru's intentional `500 ms` burst debounce at **515–517 ms** / **8.6 KiB** SSE, though Tracearr's `pause` DOM settled at **2.04 s**).
  - **Uncached 30d stats:** Miru's uncached `30d` overview (`26.5 ms` PG / `29.6 ms` SQLite) includes per-day hover media lists, making it slower on a cold miss than Tracearr's narrower `top-content` (`17.8 ms`) or `plays` (`10.9 ms`) endpoints.
  - **Artwork wire size without WebP negotiation:** When clients omit `Accept: image/webp` (as in the API benchmark), Miru transcodes PNG posters to JPEG (**10.9 KiB**) while Tracearr always outputs WebP (**4.9 KiB**); in Chromium (which sends `Accept: image/webp`), Miru negotiates WebP automatically, contributing to the **366.4 KiB** cold load.

---

## Test Environment & Methodology

| Parameter | Value |
| :--- | :--- |
| **Host Hardware** | Intel Core i9-14900K (32 CPUs), 62.5 GiB RAM, Linux `7.3.6-1-cachyos-custom` |
| **Docker Engine** | `29.10.1` (isolated bridge network `miru-bench-net`) |
| **Container Limits** | `--cpus=2 --memory=512m` applied identically to every app container (`miru-sqlite`, `miru-pg`, `tautulli-bench`, `tracearr-bench`); database/cache companions (`postgres:17-alpine`, `timescale/timescaledb-ha:pg18.4-ts2.29.1`, `redis:8-alpine`) run alongside and are summed into **full stack** totals |
| **Miru Version** | `main` `fa9a31bb` (`miru:bench`, local `amd64` OCI `sha256:5c2f875df`, Distroless `base-nossl-debian13:nonroot`, 14-module Temurin JDK 25 `jlink`, native Rust `libmiru_img.so` transcoder, `-XX:+UseCompactObjectHeaders`, G1GC periodic uncommit, `.br`/`.gz` precompressed web assets, Ktor `Compression`) |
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
| **App image — compressed (`amd64`)** | `78.7 MiB` | `78.7 MiB` | **`72.8 MiB`** | `862.6 MiB` |
| **App image — unpacked (`amd64`)** | **`200.4 MiB`** | **`200.4 MiB`** | `296.1 MiB` | `2,358.6 MiB` |
| **Full stack image — compressed (`amd64`)** | `78.7 MiB` | `190.6 MiB` *(+ `111.9` PG)* | **`72.8 MiB`** | `1,444.5 MiB` *(+ `538.5` TS + `43.3` Redis)* |
| **Full stack image — unpacked (`amd64`)** | **`200.4 MiB`** | `604.8 MiB` *(+ `404.4` PG)* | `296.1 MiB` | `4,927.1 MiB` *(+ `2,393.6` TS + `174.8` Redis)* |
| **Idle 30s working set — app (median)** | `205.5 MiB` | `180.5 MiB` | **`109.3 MiB`** | `240.2 MiB` |
| **Idle 30s working set — full stack (median)** | `205.5 MiB` | `274.4 MiB` *(+ `93.9` PG)* | **`109.3 MiB`** | `871.3 MiB` *(+ `622.4` TS + `8.7` Redis)* |
| **Idle 30s anon RSS — app / stack** | `178.8 MiB` | `178.2` / `225.8 MiB` | **`106.2 MiB`** | `221.9` / `273.6 MiB` |
| **Idle CPU % — app (median / mean)** | `0.10%` / `0.45%` | `0.10%` / `0.46%` | **`0.01%`** / **`0.11%`** | `0.07%` / `0.18%` |
| **Active 3-stream working set — app / stack** | `206.0 MiB` | `181.1` / `261.3 MiB` | **`110.3 MiB`** | `199.6` / `827.6 MiB` *(+ `619.5` TS + `8.6` Redis)* |
| **Active 3-stream anon RSS — app / stack** | `179.4 MiB` | `178.9` / `212.2 MiB` | **`107.1 MiB`** | `182.5` / `230.9 MiB` |
| **Active 3-stream CPU % — app (median / mean)** | `0.09%` / `0.49%` | `0.10%` / `0.36%` | **`0.02%`** / **`0.18%`** | `0.12%` / `0.68%` |

- **Takeaway:** Miru's single-container SQLite stack is **18.4× smaller compressed / 24.6× smaller unpacked** than Tracearr's required TimescaleDB + Redis stack and uses **4.0×–4.2× less working-set RAM** (`205.5–206.0 MiB` vs `827.6–871.3 MiB`). Even with PostgreSQL 17, Miru's full stack stays at **261–274 MiB** (under a third of Tracearr's stack). Tautulli remains the lowest-RAM option at **109–110 MiB**.

---

## 2. Cold Startup & 10,000-Play Tautulli Migration Speed

Cold startup measured across **5 `docker run` trials** per target up to HTTP `200` readiness (`/readyz` for Miru, `/status` for Tautulli, `/api/v1/setup/status` for Tracearr — Tracearr's `/health` returns `200` during its startup maintenance gate before DB/Redis readiness):

| Target / Configuration | Cold Start Median | Min | Max | 10k-Play Tautulli Import |
| :--- | :---: | :---: | :---: | :---: |
| **Miru SQLite (10k-play DB)** | **`1,105.4 ms`** | `1,079.3 ms` | `1,167.5 ms` | **`936.5 ms`** *(direct SQLite stream)* |
| **Miru SQLite (empty DB + Flyway)** | `1,275.9 ms` | `1,244.1 ms` | `1,313.5 ms` | — |
| **Miru PostgreSQL 17 (10k DB, warm PG)** | `1,196.9 ms` | `1,130.4 ms` | `1,265.3 ms` | `2,159.6 ms` *(direct SQLite stream)* |
| **Tautulli SQLite (10k-play DB)** | `1,298.8 ms` | `1,291.1 ms` | `1,415.2 ms` | — *(source DB)* |
| **Tracearr (10k DB, warm TS + Redis)** | `1,778.5 ms` | `1,750.8 ms` | `1,788.4 ms` | `8,578.9 ms` *(via Tautulli HTTP API)* |

- **Takeaway:** Miru boots faster than both Tautulli and Tracearr, and imports 10,000 plays in under a second on SQLite — **9.2× faster** (**4.0× faster** on PostgreSQL) than Tracearr's HTTP-API importer, with `0` skipped or malformed rows across all targets.

---

## 3. Real-Time Responsiveness

Measured over **5 trials each** for `start`, `pause`, and `stop` triggered by Mock Plex `PlaySessionStateNotification` frames (broadcast simultaneously over Plex WebSocket for Miru/Tautulli and Plex EventSource SSE for Tracearr):

| Stage & Event (median) | Miru (WS → SSE / DOM) | Tautulli (WS → SQLite / 10s Poll) | Tracearr (SSE → Socket.io / DOM) |
| :--- | :---: | :---: | :---: |
| **Backend reaction — `start`** | `506.33 ms` *(SSE event)* | `16.47 ms` *(SQLite row)* | **`8.28 ms`** *(Socket.io event)* |
| **Backend reaction — `pause`** | `505.93 ms` *(SSE event)* | `16.34 ms` *(SQLite row)* | **`10.14 ms`** *(Socket.io event)* |
| **Backend reaction — `stop`** | `506.77 ms` *(SSE event)* | `16.44 ms` *(SQLite delete)* | **`9.76 ms`** *(Socket.io event)* |
| **Browser UI DOM — `start`** | `516.72 ms` | `9.50 s` | **`47.04 ms`** |
| **Browser UI DOM — `pause`** | **`514.60 ms`** | `9.49 s` | `2.04 s` |
| **Browser UI DOM — `stop`** | `516.13 ms` | `9.50 s` | **`36.67 ms`** |

- **Architectural comparison:**
  - **Tracearr** forwards Plex SSE events immediately over Socket.io with no debounce, delivering **~37–47 ms** `start`/`stop` DOM updates (though `pause` UI badge updates took **2.04 s** in Playwright despite `10.14 ms` Socket.io delivery).
  - **Miru** intentionally applies a `500 ms` burst debounce window (`SessionReconciler.DEFAULT_DEBOUNCE_WINDOW`) to coalesce noisy seek/buffer storms before pushing shared pre-encoded SSE frames, yielding consistent **515–517 ms** end-to-end updates across all three transitions (~`6–17 ms` of real overhead above the debounce) — **18× faster** than Tautulli's `10 s` poll.
  - **Tautulli** ingests Plex WS frames quickly (`16 ms` to SQLite) but relies on a `10 s` browser polling loop (`~9.5 s` DOM latency).

---

## 4. Query & API Latency (10,000 Plays)

### Uncached / Cold DB Computation (`c = 1`)

Every row below executes real database computation (no cache hits): Miru's stats rows invalidate `StatsResultCache` before every trial (20 trials), Tracearr's dashboard row varies IANA timezones to miss Redis (20 trials), and all history + Tracearr `top-content`/`plays`/`user` + Tautulli endpoints query their database directly.

| Workload (p50 / p95 / p99) | Miru SQLite | Miru PostgreSQL 17 | Tautulli SQLite | Tracearr (TimescaleDB) |
| :--- | :---: | :---: | :---: | :---: |
| **History p.1** *(50 rows)* | **`2.74`** / `3.91` / `4.97 ms` | `2.77` / `4.58` / `6.46 ms` | `2.97` / `3.30` / `4.06 ms` | `9.48` / `11.85` / `13.32 ms` |
| **History deep p.20** *(offset 950 / cursor)* | **`2.06`** / `2.53` / `2.69 ms` | `2.33` / `2.79` / `3.14 ms` | `7.87` / `8.34` / `8.80 ms` | `8.82` / `10.69` / `12.07 ms` *(cursor)* |
| **History filtered** *(movies + search)* | **`2.91`** / `4.59` / `5.54 ms` | `4.70` / `5.14` / `6.23 ms` | `16.31` / `16.77` / `17.09 ms` | `10.96` / `12.76` / `14.16 ms` |
| **30d overview stats (uncached)** | `29.59` / `38.03` / `43.28 ms` | `26.47` / `38.05` / `42.18 ms` | `80.02` / `95.60` / `97.10 ms` | `17.80 ms` *(top)* / **`10.92 ms`** *(plays)* |
| **All-time overview stats (uncached)** | **`2.15`** / `3.00` / `4.21 ms` | `2.75` / `4.81` / `5.92 ms` | `81.37` / `98.69` / `101.66 ms` | `16.97 ms` *(top)* / `11.97 ms` *(plays)* |
| **User stats (uncached)** | **`3.33`** / `3.67` / `5.99 ms` | `3.90` / `5.20` / `5.40 ms` | `1.57 ms` *(watch)* / `1.31 ms` *(player)* | `9.52` / `11.07` / `11.95 ms` |
| **Dashboard summary (Redis miss)** | — | — | — | `1.98` / `3.02` / `3.07 ms` |
| **Artwork proxy — cache miss** *(20 items)* | `3.11` / `4.95` / `24.60 ms` *(native Rust)* | — | **`1.22`** / `2.04` / `2.33 ms` *(passthrough)* | `9.70` / `10.72` / `10.95 ms` *(sharp WebP)* |

### Warm / Repeated Single-Client (`c = 1`)

20 warm-up + 200 measured requests (`Miru` stats served from `StatsResultCache`, `Tracearr` `/stats/dashboard` served from Redis; all history and remaining Tracearr/Tautulli endpoints hit DB):

| Workload (`c = 1`, p50 / p99 & req/s) | Miru SQLite | Miru PostgreSQL 17 | Tautulli SQLite | Tracearr |
| :--- | :---: | :---: | :---: | :---: |
| **30d overview stats** | **`0.87`** / `2.39 ms` (**`1,028 req/s`**) | `0.93` / `2.41 ms` (`986 req/s`) | `80.02` / `97.10 ms` (`12.2 req/s`) | `17.80 ms` (`56 req/s`, *top*) / `10.92 ms` (`90 req/s`, *plays*) |
| **All-time overview stats** | **`0.46`** / `1.44 ms` (**`2,020 req/s`**) | `0.49` / `1.88 ms` (`1,850 req/s`) | `81.37` / `101.66 ms` (`12.0 req/s`) | `16.97 ms` (`58 req/s`, *top*) / `11.97 ms` (`83 req/s`, *plays*) |
| **User stats** | **`0.48`** / `1.29 ms` (**`1,946 req/s`**) | `0.54` / `1.41 ms` (`1,754 req/s`) | `1.57 ms` (`626`) / `1.31 ms` (`671`) | `9.52` / `11.95 ms` (`104 req/s`) |
| **Dashboard summary (Redis hit)** | — | — | — | `0.97` / `1.64 ms` (`1,038 req/s`) |
| **Artwork proxy — cache hit** | **`0.22`** / `0.55 ms` (**`4,279 req/s`**) | — | `0.64` / `1.72 ms` (`1,333 req/s`) | `0.22` / `0.80 ms` (`4,225 req/s`) |

### Concurrent Load (`c = 10`)

| Workload (`c = 10`, p50 / p99 & req/s) | Miru SQLite | Miru PostgreSQL 17 | Tautulli SQLite | Tracearr |
| :--- | :---: | :---: | :---: | :---: |
| **History p.1** *(50 rows, uncached)* | **`3.71`** / `7.67 ms` (**`2,467 req/s`**) | `4.55` / `10.48 ms` (`1,948 req/s`) | `39.92` / `1,098.0 ms` (`176 req/s`) | `25.63` / `39.43 ms` (`379 req/s`) |
| **History deep p.20** *(uncached)* | `3.56` / `7.07 ms` (**`2,608 req/s`**) | **`3.39`** / `7.30 ms` (`2,579 req/s`) | `76.55` / `1,154.7 ms` (`102 req/s`) | `24.09` / `33.88 ms` (`414 req/s`) *(cursor)* |
| **History filtered** *(uncached)* | **`7.10`** / `10.28 ms` (**`1,363 req/s`**) | `7.18` / `16.19 ms` (`1,184 req/s`) | `379.85` / `438.92 ms` (`26.6 req/s`) | `26.05` / `39.23 ms` (`367 req/s`) |
| **30d stats** | `2.51` / `5.61 ms` (`3,609 req/s`) | **`2.30`** / `5.26 ms` (**`3,801 req/s`**) | `976.80` / `1,578.4 ms` (`9.7 req/s`) | `22.91 ms` (`405 req/s`, *top*) / `14.08 ms` (`663 req/s`, *plays*) |
| **All-time stats** | **`1.05`** / `3.00 ms` (`7,489 req/s`) | `1.13` / `2.23 ms` (**`8,242 req/s`**) | `1,133.6` / `1,816.7 ms` (`9.1 req/s`) | `23.00 ms` (`411 req/s`, *top*) / `13.66 ms` (`680 req/s`, *plays*) |
| **User stats** | `1.29` / `2.93 ms` (`6,686 req/s`) | **`1.07`** / `2.89 ms` (**`8,352 req/s`**) | `4.95 ms` (`197`) / `5.38 ms` (`189`) | `24.72` / `65.29 ms` (`360 req/s`) |
| **Dashboard summary (Redis hit)** | — | — | — | `5.20` / `8.07 ms` (`1,885 req/s`) |
| **Artwork proxy — cache hit** | **`0.42`** / `1.96 ms` (**`17,525 req/s`**) | — | `4.55` / `1,026.0 ms` (`195 req/s`) | `0.71` / `1.82 ms` (`11,601 req/s`) |

### Wire Payload Sizes (`c = 1` Average Wire Bytes)

| Workload | Miru SQLite | Tautulli | Tracearr |
| :--- | :---: | :---: | :---: |
| **History p.1 (50 rows)** | `4.7 KiB` *(gzip)* | `4.9 KiB` *(gzip)* | `7.0 KiB` *(gzip)* |
| **30d stats** | `5.9 KiB` *(gzip, full overview)* | `3.6 KiB` *(gzip)* | `592 B` *(top-content)* + `193 B` *(plays)* |
| **All-time stats** | `2.6 KiB` *(gzip, full overview)* | `3.6 KiB` *(gzip)* | `592 B` *(top-content)* + `289 B` *(plays)* |
| **User stats** | `1.7 KiB` *(gzip, combined)* | `154 B` *(watch)* + `292 B` *(player)* | `1.2 KiB` *(gzip, combined)* |
| **Artwork cache hit** | `10.9 KiB` *(JPEG; WebP on `Accept: image/webp`)* | `18.4 KiB` *(PNG)* | `4.9 KiB` *(WebP)* |

---

## 5. Frontend Load & 30s Live Update Overhead

Measured in headless Playwright Chromium (`1440×900`, HTTP cache disabled, 5 cold loads per app; live overhead tracks both HTTP and CDP WebSocket frames over 30 s with 3 active streams):

| Metric (median) | Miru (Svelte 5 SPA) | Tautulli (Mako / jQuery) | Tracearr (React SPA) |
| :--- | :---: | :---: | :---: |
| **Static bundle on disk (gzipped)** | **`433.1 KiB` JS + `20.2 KiB` CSS** (`64` files; `391.8 KiB` `.br` precompressed) | *Server-rendered HTML/static* | `3,844.7 KiB` JS + `78.5 KiB` CSS (`1,361` files) |
| **Cold load requests** | `36` | `52` | **`28`** |
| **Cold load wire transfer** | **`366.4 KiB`** *(precompressed `.br` + WebP posters)* | `499.4 KiB` *(gzip)* | `1,360.1 KiB` *(gzip)* |
| **Script wire transfer** | **`173.8 KiB`** | `183.8 KiB` | `1,184.8 KiB` |
| **DOMContentLoaded** | **`17.7 ms`** | `63.6 ms` | `209.5 ms` |
| **First Contentful Paint (FCP)** | `96 ms` | **`40 ms`** | `228 ms` |
| **Largest Contentful Paint (LCP)** | **`120 ms`** | `180 ms` | `324 ms` |
| **30s live overhead (3 streams)** | `1` SSE connection / `8.6 KiB` | `3` HTTP polls / `64.8 KiB` | **`4` HTTP + `2` WS frames / `4.2 KiB`** |

- **Takeaway:** Miru's Svelte 5 PWA delivers a **3.7× lighter cold load** (`366.4 KiB` vs `1,360.1 KiB`), **6.8× less initial JavaScript** (`173.8 KiB` vs `1,184.8 KiB`), and **2.7× faster LCP** (`120 ms` vs `324 ms`) than Tracearr's React SPA, while also beating Tautulli on total cold transfer (`366.4 KiB` vs `499.4 KiB`), DCL (`17.7 ms` vs `63.6 ms`), and LCP (`120 ms` vs `180 ms`), and cutting 30-second live monitoring traffic by **7.5×** compared to Tautulli's polling.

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
