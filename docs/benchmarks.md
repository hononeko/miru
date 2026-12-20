# Miru vs. Tautulli vs. Tracearr Performance Benchmarks

Reproducible side-by-side comparison of **Miru** (Kotlin 2.4 / Ktor 3 / JDK 25 `jlink` + native Rust `libmiru_img.so` on Distroless, tested with both **SQLite** and **PostgreSQL 17**), **Tautulli** (`v2.19.1` at 10k/100k, `v2.19.2` at 1M, Python / CherryPy, SQLite), and **Tracearr** (`v3.3.0`, Node.js / Fastify, TimescaleDB PG 18 + Redis 8) across **10,000-play**, **100,000-play**, and **1,000,000-play** shared datasets under identical app container CPU and memory limits (`2 vCPU`, `512 MiB` RAM).

> [!NOTE]
> All benchmarks were run with the modular [`benchmarks/run.mjs`](../benchmarks/run.mjs) Docker + Playwright harness against Tautulli (`v2.19.1` `sha256:96eaa1659` at 10k/100k; `v2.19.2` at 1M) and Tracearr `v3.3.0` (`sha256:96ad2b887` / `sha256:37ddcc5b2` + `timescale/timescaledb-ha:pg18.4-ts2.29.1` + `redis:8-alpine`):
> - **10,000-play & 100,000-play Miru runs (refreshed 2026-12-15):** Miru `main` (`c0596211` / `sha256:4b6ec11cb` at 10k; `c4b79b04` / `sha256:dab2a91f2` at 100k; Docker `29.10.2`, Linux `7.3.8-2-cachyos-custom`, `postgres:17-alpine` `114.6 / 418.7 MiB`), compared against the 2026-12-07 Tautulli and Tracearr baselines.
> - **1,000,000-play 4-way scaling run (2026-12-20):** Miru SQLite & PostgreSQL 17 (`main` `55727269`, local `amd64` OCI digest `sha256:0cd315a9e`), Tautulli `v2.19.2`, and Tracearr `v3.3.0` (Docker `29.10.2`, Linux `7.3.8-2-cachyos-custom`) on the identical `882.3 MiB` `seed-tautulli-db.mjs` dataset on NVMe `/var/tmp`.
>
> Precompressed `.br`/`.gz` static assets, API `gzip` compression (`GZIP_ENABLED=true` enabled on Tracearr for fair direct-access parity), and authentication were enabled on all targets. Large-dataset runs set `TMPDIR=/var/tmp` (NVMe-backed) so bind-mounted databases do not charge `tmpfs` pages against container cgroup limits.

> [!IMPORTANT]
> **Uncached vs. cached transparency:** This suite measures **both** uncached database computation (`c=1`, explicitly invalidating Miru's `StatsResultCache` before every trial and varying timezones to bypass Tracearr's Redis dashboard cache) **and** warm repeated load (`c=1` and `c=10`, 200 requests after 20 warm-up requests). History pagination (page 1, deep page 20, and filtered search) and artwork cache misses are **always uncached** across every target.

---

## Executive Summary

- **17×–23× smaller stack image & lowest stack RAM at 100k plays:** Miru's Distroless image (including the native Rust `libmiru_img.so` transcoder) is **83.9 MiB** compressed / **211.6 MiB** unpacked (`amd64`), compared to Tautulli's **72.8 MiB / 296.1 MiB** and Tracearr's **862.6 MiB / 2,358.6 MiB** app image (**1,444.5 MiB / 4,927.1 MiB** full stack with TimescaleDB + Redis). At **10k plays**, Tautulli uses the least RAM (`109–110 MiB` vs. Miru SQLite `189–212 MiB` / Miru PG stack `262–279 MiB` / Tracearr stack `828–871 MiB`), but at **100k plays** Tautulli climbs to **`470–472 MiB`** while **Miru SQLite holds `194–195 MiB`** (**2.4× less RAM than Tautulli** and **5.2× less than Tracearr's `987–1,008 MiB` stack**) and **Miru PG's full stack (`387–396 MiB`) stays well below Tautulli alone**.
- **5×–30× higher concurrent uncached history throughput:** Under `c=10` concurrency:
  - **10k plays:** Miru SQLite serves page-1 history at **3.70 ms (`2,491 req/s`)** and deep page-20 at **4.25 ms (`2,172 req/s`)** — **5.2×–6.6×** Tracearr (`379–414 req/s`) and **14×–21.3×** Tautulli (`102–176 req/s`), while Miru PG hits **5.55 ms (`1,660 req/s`)** on filtered movie title search (**4.5×** Tracearr's `367 req/s` and **62×** Tautulli's `26.6 req/s`).
  - **100k plays:** Miru SQLite holds **`2,086–2,548 req/s` (`3.67–4.43 ms`)** and Miru PG holds **`1,784–2,018 req/s` (`4.35–5.02 ms`)** — **11×–30×** Tracearr (`190–193 req/s`, `50 ms`) and Tautulli (`70–183 req/s`, `39–143 ms`). On filtered movie title search (`mediaType=movie` + substring), Miru PG hits **`857 req/s` (`11.0 ms`)** and Miru SQLite hits **`261 req/s` (`37.5 ms`)** vs. Tracearr's `159 req/s` (`60.5 ms`) and Tautulli's `2.3 req/s` (`4.20 s`).
- **Constant-time uncached all-time analytics (`2–4.5 ms` from 10k to 1M plays) & 7.2k–19.8k req/s warm stats:** Even with `StatsResultCache` forcibly invalidated before every trial, Miru computes all-time overview stats via Rollups v3 in **`2.26–2.68 ms`** at 10k plays, **`3.02–4.26 ms`** at 100k plays (**40×–53× faster** than Tracearr's `119 ms` plays / `160 ms` top and **441× faster** than Tautulli's `1.33 s`), and **`3.39 ms`** (PG) / **`4.51 ms`** (SQLite) at **1,000,000 plays**. Under warm `c=10` load, Miru's pre-gzipped stats cache serves **`9,479–16,604 req/s`** at 10k plays, **`7,206–16,208 req/s`** at 100k plays, and **`10,444–19,785 req/s`** at 1M plays.
- **2.4×–2.7× faster local artwork transcoding & ~15.3k–16.2k req/s cache hits:** Miru's native Rust `libmiru_img.so` transcoder handles cache-miss resizing in **`3.53–3.61 ms`** vs. Tracearr's **`8.53–9.70 ms`** (`sharp`), while L1/L2 cache hits serve **`15,261–16,235 req/s`** (`0.49–0.55 ms` p50).
- **Lightest frontend cold load (`375 KiB`) & fastest LCP (`96 ms`) at 10k–100k plays:** Miru's Svelte 5 PWA transfers **`375.1 KiB`** uncached at 10k (**`96 ms` LCP**, **`21.7 ms` DCL**) and **`374.9 KiB`** at 100k (**`96 ms` LCP**, **`20.5 ms` DCL**) — **3.6× lighter** and **3.4× faster LCP** than Tracearr (`1,360.1 KiB` / `324–328 ms` LCP), and **12.2× faster LCP** than Tautulli at 100k, whose server-rendered home page regresses from `180 ms` (10k) to **`1.17 s`** (100k).
- **Fast cold startup & 2.2×–11× faster Tautulli imports:** Miru reaches `/readyz` in **`1.30–1.39 s`** at 10k plays, **`1.32–1.41 s`** at 100k plays, and **`1.41 s`** (SQLite) / **`1.61 s`** (PG) at 1M plays — matching or beating Tautulli (`1.30–1.63 s`) and Tracearr (`1.78–1.82 s`). Direct SQLite streaming imports 10k plays in **`901.6 ms`** (SQLite) / **`2.05 s`** (PG) vs. Tracearr's `8.58 s`, 100k plays in **`13.53 s`** (SQLite) / **`21.24 s`** (PG) vs. Tracearr's **`46.45–50.05 s`**, and 1M plays in **`167.1 s` (`2.8 min`)** on PG vs. Tracearr's **`30.7 min`**.
- **Honest trade-offs:**
  - **10k-play RAM & FCP:** At 10k plays, Tautulli uses roughly half Miru's RAM (`109–110 MiB`) and paints initial text earlier (`40–44 ms` FCP vs. Miru's `96 ms`), though Miru wins LCP at both 10k (`96 ms` vs. `180 ms`) and 100k (`96 ms` vs. `1.17 s`), and uses less than half Tautulli's RAM at 100k (`194 MiB` vs. `470 MiB`).
  - **Live start/stop DOM latency & live wire bytes:** Tracearr's undebounced Plex SSE → Socket.io pipeline updates the browser DOM in **`37–64 ms`** (`start`/`stop`) with **`1.3–4.2 KiB`** over 30 s (though `pause` settled at **`2.04 s`**), vs. Miru's intentional `500 ms` burst debounce at **`527–532 ms`** across all transitions (`10.4 KiB` SSE, still **18× faster** than Tautulli's `9.5 s` poll).
  - **Uncached `30d` overview stats:** Miru's uncached `30d` overview streams per-day hover media lists (`forEachDailyMediaPlay`), making a cold cache miss heavier than Tracearr's narrower `top-content`/`plays` endpoints (`24.7–33.7 ms` at 10k, `179.5–208.4 ms` at 100k vs. Tracearr's `112.7–163.1 ms`, and `1.93 s` PG / `3.56 s` SQLite at 1M plays where ~312k plays fall inside 30 days).
  - **SQLite vs. PostgreSQL above ~200k plays:** Miru SQLite now completes **all** 1,000,000-play workloads inside `202–240 MiB` RAM (`1.41 s` cold start, `2,533 req/s` p.1 history, `4.51 ms` all-time stats, zero timeouts), but **PostgreSQL 17 is still recommended above ~200k–500k plays** for **16× faster 1M imports** (`2.8 min` vs. `45.9 min`), **16× faster filtered title search** (`103.2` vs. `6.4 req/s`), and faster uncached `30d` overview (`1.93 s` vs. `3.56 s`).
  - **Artwork wire size without WebP negotiation:** When HTTP clients omit `Accept: image/webp` (as in the API benchmark), Miru transcodes PNG posters to JPEG (`10.9 KiB`) while Tracearr always outputs WebP (`4.9 KiB`); browsers send `Accept: image/webp` and receive WebP automatically.

---

## Test Environment & Methodology

| Parameter | Value |
| :--- | :--- |
| **Host Hardware** | Intel Core i9-14900K (32 CPUs), 62.5 GiB RAM, Linux `7.3.8-2-cachyos-custom` *(10k & 100k Miru)* / `7.3.6-1-cachyos-custom` *(2026-12-07 runs)* |
| **Docker Engine** | `29.10.2` *(10k & 100k Miru)* / `29.10.1` *(2026-12-07 runs)* (isolated bridge network `miru-bench-net`) |
| **Container Limits** | `--cpus=2 --memory=512m` applied identically to every app container (`miru-sqlite`, `miru-pg`, `tautulli-bench`, `tracearr-bench`); database/cache companions (`postgres:17-alpine`, `timescale/timescaledb-ha:pg18.4-ts2.29.1`, `redis:8-alpine`) run alongside and are summed into **full stack** totals |
| **Miru Versions** | **10k:** `main` `c0596211` (`sha256:4b6ec11cb`, 2026-12-15) · **100k:** `main` `c4b79b04` (`sha256:dab2a91f2`, 2026-12-15) · **1M (SQLite & PG):** `main` `55727269` (`sha256:0cd315a9e`, 2026-12-20) — Distroless `base-nossl-debian13:nonroot`, 14-module Temurin JDK 25 `jlink`, native Rust `libmiru_img.so`, `-XX:+UseCompactObjectHeaders`, G1GC periodic uncommit, `.br`/`.gz` precompressed web assets, Ktor `Compression` |
| **Tautulli Version** | `ghcr.io/tautulli/tautulli:latest` (`v2.19.1`, `amd64` digest `sha256:96eaa1659`) |
| **Tracearr Version** | `ghcr.io/connorgallopo/tracearr:latest` (`v3.3.0`, `amd64` digest `sha256:96ad2b887`) + `timescale/timescaledb-ha:pg18.4-ts2.29.1` + `redis:8-alpine`, `GZIP_ENABLED=true` |
| **Mock Plex Server** | Local Bun server serving JSON (Miru/Tracearr) & XML (Tautulli), Plex WebSocket `/:/websockets/notifications` (Miru/Tautulli), Plex EventSource SSE `/:/eventsource/notifications` (Tracearr), isolated mock `https://plex.tv` TLS for Tracearr user sync, and deterministic `300×450` PNG posters (`18.4 KiB`) |
| **Datasets** | Deterministic `10,000`-play, `100,000`-play, and `1,000,000`-play datasets across `365` days (`10` users, `300` movies/episodes, mixed Direct Play / Direct Stream / HW & SW Transcode) seeded into Tautulli SQLite and imported (`0` skipped) into Miru SQLite, Miru PostgreSQL 17, and Tracearr |
| **Auth & Compression** | Authentication enabled on all targets (`X-Api-Key` / `miru_session` for Miru, `apikey=` / JWT cookie for Tautulli, Better Auth session cookie for Tracearr). HTTP benchmarks use keep-alive clients sending `Accept-Encoding: gzip, deflate, br` and record both wire and decoded bytes. Tracearr's 1,000 req/min rate limiter is respected via pre-flight window waits (never bypassed). |

---

## 1. Image Footprint & Resource Usage (`10k` vs. `100k` Plays)

Sampled at 1-second intervals for **30 seconds** starting 5 seconds after dataset import (idle), followed immediately by **3 concurrent active streams** (1 Direct Play, 1 Direct Stream, 1 HW Transcode). Values show **`10k` / `100k`** where dataset size affects runtime footprint:

| Workload / Metric | Miru (SQLite) | Miru (PostgreSQL 17) | Tautulli (SQLite) | Tracearr (TimescaleDB + Redis) |
| :--- | :---: | :---: | :---: | :---: |
| **App image — compressed (`amd64`)** | `83.9 MiB` | `83.9 MiB` | **`72.8 MiB`** | `862.6 MiB` |
| **App image — unpacked (`amd64`)** | **`211.6 MiB`** | **`211.6 MiB`** | `296.1 MiB` | `2,358.6 MiB` |
| **Full stack image — compressed (`amd64`)** | `83.9 MiB` | `198.5 MiB` *(+ `114.6` PG)* | **`72.8 MiB`** | `1,444.5 MiB` *(+ `538.5` TS + `43.3` Redis)* |
| **Full stack image — unpacked (`amd64`)** | **`211.6 MiB`** | `630.3 MiB` *(+ `418.7` PG)* | `296.1 MiB` | `4,927.1 MiB` *(+ `2,393.6` TS + `174.8` Redis)* |
| **Idle 30s working set — app (`10k` / `100k`)** | `212.0` / **`193.9 MiB`** | `202.9` / `207.3 MiB` | **`109.3`** / `470.0 MiB` | `240.2` / `219.3 MiB` |
| **Idle 30s working set — full stack (`10k` / `100k`)** | `212.0` / **`193.9 MiB`** | `279.2` / `396.4 MiB` | **`109.3`** / `470.0 MiB` | `871.3` / `1,007.9 MiB` |
| **Idle 30s anon RSS — app (`10k` / `100k`)** | `208.9` / **`191.1 MiB`** | `200.6` / `204.7 MiB` | **`106.2`** / `462.2 MiB` | `221.9` / `201.1 MiB` |
| **Idle CPU % — app median (`10k` / `100k`)** | `0.14%` / `0.13%` | `0.13%` / `0.11%` | **`0.01%`** / **`0.02%`** | `0.07%` / `0.12%` |
| **Active 3-stream working set — app (`10k` / `100k`)** | `189.0` / **`194.5 MiB`** | `188.5` / `202.3 MiB` | **`110.3`** / `471.5 MiB` | `199.6` / `197.3 MiB` |
| **Active 3-stream working set — stack (`10k` / `100k`)** | `189.0` / **`194.5 MiB`** | `262.1` / `387.4 MiB` | **`110.3`** / `471.5 MiB` | `827.6` / `986.6 MiB` |
| **Active 3-stream CPU % — app median (`10k` / `100k`)** | `0.11%` / `0.13%` | `0.11%` / `0.12%` | **`0.02%`** / **`0.02%`** | `0.12%` / `0.12%` |

- **Takeaway:** At `10k` plays, Tautulli uses the least RAM (`109–110 MiB`), while Miru SQLite (`189–212 MiB`) and Miru PG (`262–279 MiB`) use `3.1×–4.4×` less stack RAM than Tracearr (`828–871 MiB`). At `100k` plays, Tautulli's working set jumps **4.3×** to `470–472 MiB` (nearly hitting the `512 MiB` limit), making **Miru SQLite (`194–195 MiB`) the lowest-RAM option by 2.4×** — and even Miru's full PostgreSQL 17 stack (`387–396 MiB`) stays well below Tautulli alone and **2.5× below** Tracearr (`987–1,008 MiB`).

---

## 2. Cold Startup & Tautulli Migration Speed (`10k` vs. `100k` Plays)

Cold startup measured across **5 `docker run` trials** per target up to HTTP `200` readiness (`/readyz` for Miru, `/status` for Tautulli, `/api/v1/setup/status` for Tracearr):

| Target / Configuration | Cold Start (`10k` DB) | Cold Start (`100k` DB) | `10k`-Play Import | `100k`-Play Import |
| :--- | :---: | :---: | :---: | :---: |
| **Miru SQLite** | `1,300.9 ms` *(1,234–1,344)* | **`1,316.6 ms`** *(1,284–1,333)* | **`901.6 ms`** *(direct SQLite)* | **`13.53 s`** *(direct SQLite)* |
| **Miru SQLite (empty DB + Flyway)** | `1,500.4 ms` *(1,473–1,517)* | `1,506.6 ms` *(1,499–1,584)* | — | — |
| **Miru PostgreSQL 17 (warm PG)** | `1,391.1 ms` *(1,295–1,421)* | `1,409.5 ms` *(1,364–1,422)* | `2,048.4 ms` *(direct SQLite)* | `21.24 s` *(direct SQLite)* |
| **Tautulli SQLite** | **`1,298.8 ms`** *(1,291–1,415)* | `1,394.9 ms` *(1,312–1,427)* | — *(source DB)* | — *(source DB)* |
| **Tracearr (warm TS + Redis)** | `1,778.5 ms` *(1,751–1,788)* | `1,820.0 ms` | `8,578.9 ms` *(Tautulli API)* | `46.45–50.05 s` *(Tautulli API)* |

- **Takeaway:** Cold startup holds at `1.30–1.41 s` across 10k and 100k plays, matching Tautulli (`1.30–1.39 s`) and beating Tracearr (`1.78–1.82 s`). Miru imports 10k plays **4.2×–9.5× faster** and 100k plays **2.2×–3.7× faster** than Tracearr, with `0` skipped or malformed rows across every run.

---

## 3. Real-Time Responsiveness (`10k` vs. `100k` Plays)

Measured over **5 trials each** for `start`, `pause`, and `stop` triggered by Mock Plex `PlaySessionStateNotification` frames (broadcast simultaneously over Plex WebSocket for Miru/Tautulli and Plex EventSource SSE for Tracearr):

| Stage & Event (median, `10k` / `100k`) | Miru (WS → SSE / DOM) | Tautulli (WS → SQLite / 10s Poll) | Tracearr (SSE → Socket.io / DOM) |
| :--- | :---: | :---: | :---: |
| **Backend reaction — `start`** | `517.1` / `515.2 ms` *(SSE)* | `16.5` / `18.5 ms` *(SQLite row)* | **`8.3`** / `31.1 ms` *(Socket.io)* |
| **Backend reaction — `pause`** | `515.3` / `517.9 ms` *(SSE)* | `16.3` / `19.4 ms` *(SQLite row)* | **`10.1`** / **`6.5 ms`** *(Socket.io)* |
| **Backend reaction — `stop`** | `515.1` / `517.7 ms` *(SSE)* | `16.4` / `18.9 ms` *(SQLite delete)* | **`9.8`** / **`6.5 ms`** *(Socket.io)* |
| **Browser UI DOM — `start`** | `532.0` / `530.8 ms` | `9.50` / `9.52 s` | **`47.0`** / **`64.2 ms`** |
| **Browser UI DOM — `pause`** | **`529.4`** / **`528.8 ms`** | `9.49` / `9.48 s` | `2.04` / `2.04 s` |
| **Browser UI DOM — `stop`** | `527.0` / `527.7 ms` | `9.50` / `9.50 s` | **`36.7`** / **`43.1 ms`** |

- **Architectural comparison:** Real-time latency is independent of library size across all three tools. **Tracearr** forwards Plex SSE events immediately over Socket.io (`37–64 ms` `start`/`stop` DOM, `2.04 s` `pause` DOM). **Miru** applies an intentional `500 ms` burst debounce (`SessionReconciler.DEFAULT_DEBOUNCE_WINDOW`) to coalesce seek/buffer storms before pushing shared pre-encoded SSE frames, delivering consistent **`527–532 ms`** DOM updates across all transitions (**18× faster** than Tautulli's `10 s` browser polling loop).

---

## 4. Query & API Latency (`10k` vs. `100k` Plays)

### Uncached / Cold DB Computation (`c = 1`, `p50 / p99`)

Every row below executes real database computation (no cache hits): Miru's stats rows invalidate `StatsResultCache` before every trial (20 trials), Tracearr's dashboard row varies IANA timezones to miss Redis (20 trials), and all history + Tracearr `top-content`/`plays`/`user` + Tautulli endpoints query their database directly.

| Workload (`c = 1`, `p50 / p99`) | Dataset | Miru SQLite | Miru PostgreSQL 17 | Tautulli SQLite | Tracearr (TimescaleDB) |
| :--- | :---: | :---: | :---: | :---: | :---: |
| **History p.1** *(50 rows)* | `10k` | `2.97` / `6.56 ms` | **`2.54`** / `6.11 ms` | `2.97` / `4.06 ms` | `9.48` / `13.32 ms` |
| | `100k` | `2.91` / `5.49 ms` | **`2.60`** / `4.16 ms` | `5.44` / `6.31 ms` | `34.66` / `39.19 ms` |
| **History deep p.20** *(offset 950 / cursor)* | `10k` | **`2.91`** / `5.38 ms` | `3.12` / `5.21 ms` | `7.87` / `8.80 ms` | `8.82` / `12.07 ms` *(cursor)* |
| | `100k` | **`3.01`** / `5.75 ms` | `3.07` / `5.65 ms` | `11.33` / `12.68 ms` | `35.25` / `39.70 ms` *(cursor)* |
| **History filtered** *(movies + search)* | `10k` | `4.63` / `7.76 ms` | **`3.91`** / `8.85 ms` | `16.31` / `17.09 ms` | `10.96` / `14.16 ms` |
| | `100k` | `15.95` / `18.25 ms` | **`9.32`** / `11.38 ms` | `155.09` / `184.17 ms` | `49.34` / `52.01 ms` |
| **30d overview stats** *(uncached)* | `10k` | `33.73` / `39.50 ms` | `24.68` / `42.71 ms` | `80.02` / `97.10 ms` | `17.80 ms` *(top)* / **`10.92 ms`** *(plays)* |
| | `100k` | `179.48` / `200.53 ms` | `208.44` / `222.05 ms` | `1,269.6` / `1,354.4 ms` | `163.14 ms` *(top)* / **`112.74 ms`** *(plays)* |
| **All-time overview stats** *(uncached)* | `10k` | **`2.26`** / `6.29 ms` | `2.68` / `4.52 ms` | `81.37` / `101.66 ms` | `16.97 ms` *(top)* / `11.97 ms` *(plays)* |
| | `100k` | `4.26` / `7.18 ms` | **`3.02`** / `4.22 ms` | `1,330.4` / `1,441.8 ms` | `160.34 ms` *(top)* / `119.27 ms` *(plays)* |
| **User stats** *(uncached)* | `10k` | **`3.71`** / `5.00 ms` | `6.76` / `9.85 ms` | `1.57` *(watch)* / `1.31 ms` *(player)* | `9.52` / `11.95 ms` |
| | `100k` | `15.01` / `18.93 ms` | **`13.07`** / `18.66 ms` | *—¹* | `59.06` / `63.70 ms` |
| **Dashboard summary** *(Redis miss)* | `10k` / `100k` | — | — | — | `1.98` / `3.44 ms` |
| **Artwork proxy — cache miss** *(20 items)* | `10k` / `100k` | `3.53` / **`3.61 ms`** *(Rust)* | — | **`1.22 ms`** *(10k passthrough)* / *—¹* | `9.70` / `8.53 ms` *(sharp WebP)* |

### Warm / Repeated Single-Client (`c = 1`, `p50 / p99` & `req/s`)

20 warm-up + 200 measured requests (`Miru` stats served from `StatsResultCache`, `Tracearr` `/stats/dashboard` served from Redis; all history and remaining Tracearr/Tautulli endpoints hit DB):

| Workload (`c = 1`) | Dataset | Miru SQLite | Miru PostgreSQL 17 | Tautulli SQLite | Tracearr |
| :--- | :---: | :---: | :---: | :---: | :---: |
| **30d overview stats** | `10k` | `0.30` / `1.33 ms` (`2,808 req/s`) | **`0.28`** / `0.48 ms` (**`3,384 req/s`**) | `80.02 ms` (`12.2 req/s`) | `17.80 ms` (`56`, *top*) / `10.92 ms` (`90`, *plays*) |
| | `100k` | `0.29` / `0.61 ms` (`3,270 req/s`) | **`0.27`** / `0.50 ms` (**`3,476 req/s`**) | `1,269.6 ms` (`0.8 req/s`) | `163.14 ms` (`6.1`, *top*) / `112.74 ms` (`8.8`, *plays*) |
| **All-time overview stats** | `10k` | **`0.16`** / `0.84 ms` (**`5,315 req/s`**) | `0.20` / `0.44 ms` (`4,833 req/s`) | `81.37 ms` (`12.0 req/s`) | `16.97 ms` (`58`, *top*) / `11.97 ms` (`83`, *plays*) |
| | `100k` | `0.21` / `0.53 ms` (`4,136 req/s`) | **`0.19`** / `0.36 ms` (**`5,025 req/s`**) | `1,330.4 ms` (`0.8 req/s`) | `160.34 ms` (`6.2`, *top*) / `119.27 ms` (`8.4`, *plays*) |
| **User stats** | `10k` | **`0.31`** / `0.77 ms` (**`2,921 req/s`**) | `0.48` / `0.71 ms` (`2,027 req/s`) | `1.57` (`626`) / `1.31 ms` (`671`) | `9.52 ms` (`104 req/s`) |
| | `100k` | **`0.35`** / `0.97 ms` (**`2,580 req/s`**) | `0.43` / `0.69 ms` (`2,172 req/s`) | *—¹* | `59.06 ms` (`16.8 req/s`) |
| **Dashboard summary** *(Redis hit)* | `10k` / `100k` | — | — | — | `0.97 ms` (`1,038`) / `0.87 ms` (`1,127 req/s`) |
| **Artwork proxy — cache hit** | `10k` / `100k` | **`0.17`** (`5,516`) / `0.21 ms` (`4,477 req/s`) | — | `0.64 ms` (`1,333`) / *—¹* | `0.22` (`4,225`) / **`0.15 ms`** (**`6,017 req/s`**) |

*(Pre-serialized, pre-gzipped `StatsResultCache` payloads deliver `2.0k–5.3k req/s` at `c=1` across both 10k and 100k datasets.)*

### Concurrent Load (`c = 10`, `p50 / p99` & `req/s`)

| Workload (`c = 10`) | Dataset | Miru SQLite | Miru PostgreSQL 17 | Tautulli SQLite | Tracearr |
| :--- | :---: | :---: | :---: | :---: | :---: |
| **History p.1** *(50 rows, uncached)* | `10k` | **`3.70`** / `6.83 ms` (**`2,491 req/s`**) | `5.88` / `11.33 ms` (`1,579 req/s`) | `39.92` / `1,098 ms` (`176 req/s`) | `25.63` / `39.43 ms` (`379 req/s`) |
| | `100k` | **`3.67`** / `6.90 ms` (**`2,548 req/s`**) | `5.02` / `10.70 ms` (`1,784 req/s`) | `38.64` / `1,074 ms` (`183 req/s`) | `50.63` / `74.28 ms` (`190 req/s`) |
| **History deep p.20** *(uncached)* | `10k` | **`4.25`** / `7.70 ms` (**`2,172 req/s`**) | `5.67` / `11.37 ms` (`1,633 req/s`) | `76.55` / `1,155 ms` (`102 req/s`) | `24.09` / `33.88 ms` (`414 req/s`) |
| | `100k` | `4.43` / `8.00 ms` (**`2,086 req/s`**) | **`4.35`** / `11.55 ms` (`2,018 req/s`) | `143.25` / `172.7 ms` (`70.3 req/s`) | `49.94` / `68.15 ms` (`193 req/s`) |
| **History filtered** *(uncached)* | `10k` | `9.70` / `16.23 ms` (`990 req/s`) | **`5.55`** / `11.06 ms` (**`1,660 req/s`**) | `379.85` / `438.9 ms` (`26.6 req/s`) | `26.05` / `39.23 ms` (`367 req/s`) |
| | `100k` | `37.47` / `48.09 ms` (`261 req/s`) | **`11.02`** / `17.47 ms` (**`857 req/s`**) | `4,198.5` / `6,031 ms` (`2.3 req/s`) | `60.47` / `79.57 ms` (`159 req/s`) |
| **30d stats** | `10k` | `0.71` / `2.65 ms` (`10,559 req/s`) | **`0.60`** / `1.66 ms` (**`14,153 req/s`**) | `976.8` / `1,578 ms` (`9.7 req/s`) | `22.91 ms` (`405`, *top*) / `14.08 ms` (`663`, *plays*) |
| | `100k` | `1.03` / `3.44 ms` (`7,206 req/s`) | **`0.65`** / `2.33 ms` (**`12,121 req/s`**) | `26,467` / `31,451 ms` (`0.4 req/s`) | `215.76 ms` (`44.1`, *top*) / `135.71 ms` (`71.1`, *plays*) |
| **All-time stats** | `10k` | **`0.45`** / `3.44 ms` (`14,128 req/s`) | `0.56` / `1.38 ms` (**`16,604 req/s`**) | `1,133.6` / `1,817 ms` (`9.1 req/s`) | `23.00 ms` (`411`, *top*) / `13.66 ms` (`680`, *plays*) |
| | `100k` | `0.61` / `2.38 ms` (`14,664 req/s`) | **`0.57`** / `1.47 ms` (**`16,208 req/s`**) | *`ECONNRESET` (>30s)¹* | `204.44 ms` (`46.3`, *top*) / `145.70 ms` (`66.8`, *plays*) |
| **User stats** | `10k` | **`0.80`** / `3.78 ms` (`9,479 req/s`) | `0.84` / `2.53 ms` (**`10,907 req/s`**) | `4.95` (`197`) / `5.38 ms` (`189`) | `24.72` / `65.29 ms` (`360 req/s`) |
| | `100k` | **`0.66`** / `4.78 ms` (**`12,165 req/s`**) | `0.69` / `2.86 ms` (`12,015 req/s`) | *—¹* | `130.11` / `220.72 ms` (`74.9 req/s`) |
| **Dashboard summary** *(Redis hit)* | `10k` / `100k` | — | — | — | `5.20 ms` (`1,885`) / `4.33 ms` (`2,235 req/s`) |
| **Artwork proxy — cache hit** | `10k` / `100k` | **`0.55`** (`16,235`) / **`0.49 ms`** (**`15,261 req/s`**) | — | `4.55 ms` (`195`) / *—¹* | `0.71` (`11,601`) / `0.59 ms` (`15,176 req/s`) |

*¹ At `100k` plays, Tautulli's uncached `get_home_stats` took `26.5 s` p50 (`31.5 s` p99) at `30d c=10` and hit a `>30 s` socket hang-up (`ECONNRESET`) during `all c=10`, aborting Tautulli's remaining `user_stats` and `artwork` query trials.*

### Wire Payload Sizes (`c = 1` Average Wire Bytes, `10k` / `100k`)

| Workload | Miru SQLite | Tautulli | Tracearr |
| :--- | :---: | :---: | :---: |
| **History p.1 (50 rows)** | `4.8` / `4.8 KiB` *(gzip)* | `4.9` / `4.8 KiB` *(gzip)* | `7.0` / `6.7 KiB` *(gzip)* |
| **30d stats** | `5.7` / `6.1 KiB` *(gzip, full overview)* | `3.6` / `3.5 KiB` *(gzip)* | `592`–`608 B` *(top)* + `193`–`198 B` *(plays)* |
| **All-time stats** | **`918`** / **`938 B`** *(gzip, coarse buckets)* | `3.6` / `3.5 KiB` *(gzip)* | `592`–`608 B` *(top)* + `289`–`294 B` *(plays)* |
| **User stats** | `1.5` / `1.5 KiB` *(gzip, combined)* | `154 B` *(watch)* + `292 B` *(player)* | `1.2` / `1.1 KiB` *(gzip, combined)* |
| **Artwork cache hit** | `10.9 KiB` *(JPEG; WebP on `Accept: image/webp`)* | `18.4 KiB` *(PNG)* | `4.9 KiB` *(WebP)* |

---

## 5. Frontend Load & 30s Live Update Overhead (`10k` vs. `100k` Plays)

Measured in headless Playwright Chromium (`1440×900`, HTTP cache disabled, 5 cold loads per app; live overhead tracks both HTTP and CDP WebSocket frames over 30 s with 3 active streams):

| Metric (median, `10k` / `100k`) | Miru (Svelte 5 SPA) | Tautulli (Mako / jQuery) | Tracearr (React SPA) |
| :--- | :---: | :---: | :---: |
| **Static bundle on disk (gzipped)** | **`531.2 KiB` JS + `20.9–21.1 KiB` CSS** | *Server-rendered HTML/static* | `3,844.7 KiB` JS + `78.5 KiB` CSS (`1,361` files) |
| **Cold load requests** | `38` / `38` | `52` / `52` | **`28`** / **`28`** |
| **Cold load wire transfer** | **`375.1`** / **`374.9 KiB`** *(`.br` + WebP)* | `499.4` / `500.0 KiB` *(gzip)* | `1,360.1` / `1,360.1 KiB` *(gzip)* |
| **Script wire transfer** | **`181.1`** / **`181.1 KiB`** | `183.8` / `183.8 KiB` | `1,184.8` / `1,184.8 KiB` |
| **DOMContentLoaded** | **`21.7`** / **`20.5 ms`** | `63.6` / `62.8 ms` | `209.5` / `223.7 ms` |
| **First Contentful Paint (FCP)** | `96` / `96 ms` | **`40`** / **`44 ms`** | `228` / `244 ms` |
| **Largest Contentful Paint (LCP)** | **`96`** / **`96 ms`** | `180 ms` / `1,168 ms` | `324` / `328 ms` |
| **30s live overhead (3 streams)** | `1` SSE / `10.4` / `10.4 KiB` | `3` HTTP polls / `64.8` / `64.8 KiB` | **`4` HTTP + `2` WS (`4.2 KiB`) / `3` HTTP + `7` WS (`1.3 KiB`)** |

- **Takeaway:** At both `10k` (`375.1 KiB` / `96 ms` LCP) and `100k` plays (`374.9 KiB` / `96 ms` LCP), Miru's Svelte 5 PWA delivers a **3.6× lighter cold load** than Tracearr (`1,360.1 KiB`), **6.5× less initial JavaScript** (`181.1 KiB` vs. `1,184.8 KiB`), **3.4× faster LCP** than Tracearr (`324–328 ms`), and **12.2× faster LCP** than Tautulli at 100k (`1.17 s`, which degrades sharply as `get_home_stats` crosses 1 second).

---

## 6. Scaling to 1,000,000 Plays (4-Way Comparison)

Measured on the same day (`2026-12-20`) across **Miru SQLite** (`main` @ `55727269`), **Miru PostgreSQL 17** (`main` @ `55727269`), **Tautulli `v2.19.2`**, and **Tracearr `v3.3.0`** on the shared `1,000,000`-play (`882.3 MiB`) `seed-tautulli-db.mjs` dataset under identical **`2 vCPU / 512 MiB`** app container limits and NVMe `TMPDIR=/var/tmp` (`--shm-size=512m` on both `postgres:17-alpine` and `timescale/timescaledb-ha:pg18.4-ts2.29.1`):

| Metric (`1,000,000` plays) | Miru (SQLite) | Miru (PostgreSQL 17) | Tautulli (`v2.19.2`) | Tracearr (`v3.3.0`, TS + Redis) |
| :--- | :---: | :---: | :---: | :---: |
| **1M-play Tautulli import** *(0 skipped, 0 errors)* | `2,752.7 s` *(45.9 min)* | **`167.1 s`** *(2.8 min; ~5,986/s)* | *— (source DB)* | `1,839.3 s` *(30.7 min)*¹ |
| **Cold start — 1M DB (median, 5 trials)** | **`1.41 s`** *(1.36–1.43 s)* | `1.61 s` *(1.51–1.63 s)* | `1.63 s` *(1.62–1.64 s)* | `1.78 s` *(1.77–1.79 s)* |
| **Idle 30s working set — app / stack** | **`202.2 MiB`** *(163.0 anon)* | `183.7` / `403.2 MiB` | `82.4 MiB`² | `239.7` / `2,612.8 MiB` *(2.36 GiB TS)* |
| **Active 3-stream working set — app / stack** | **`239.7 MiB`** | `204.9` / `420.7 MiB` | `83.2 MiB`² | `195.4` / `2,569.9 MiB` *(2.36 GiB TS)* |
| **History p.1 (`c = 1` / `c = 10`, uncached)** | **`2.57`** / **`3.59 ms` (`2,533 req/s`)** | `2.62` / `5.23 ms` (`1,815 req/s`) | `29.9` / `37.5 ms` (`245.7 req/s`) | `363.1` / `695.9 ms` (`14.0 req/s`) |
| **History deep p.20 (`c = 1` / `c = 10`, uncached)** | `3.03` / **`4.50 ms` (`2,113 req/s`)** | **`2.69`** / `4.83 ms` (`1,944 req/s`) | `36.0` / `45.3 ms` (`139.5 req/s`, `1.12 s` p99) | `372.1` / `698.9 ms` (`13.7 req/s`) |
| **History filtered (`c = 1` / `c = 10`, uncached)** | `338.3` / `1,342 ms` (`6.4 req/s`) | **`59.1`** / **`89.9 ms` (`103.2 req/s`)** | `1,592` / `44,346 ms` (`0.2 req/s`) | `443.6` / `519.5 ms` (`18.5 req/s`) |
| **30d overview stats — uncached (`c = 1`)** | `3,562.1 ms` *(p99 `5,746 ms`)* | `1,926.0 ms` *(p99 `1,955 ms`, ~312k rows)* | **`OOMKilled` (`exit 137`)** | **`997.5 ms`** *(top)* / **`429.7 ms`** *(plays)* |
| **30d overview stats (`c = 10`)** | **`0.61 ms` (`13,019 req/s`)** *(warm)* | `0.81 ms` (`10,444 req/s`) *(warm)* | *skipped (`c = 1` OOM)* | `1,845 ms` (`4.7`, *top*) / `846 ms` (`9.9`, *plays*) |
| **All-time overview stats — uncached (`c = 1`)** | `4.51 ms` *(p99 `6.95 ms`)* | **`3.39 ms`** *(p95 `4.40` / p99 `5.01 ms`)* | **`OOMKilled` (`exit 137`)** | `990.7 ms` *(top)* / `466.7 ms` *(plays)* |
| **All-time overview stats (`c = 10`)** | **`0.38 ms` (`19,785 req/s`)** *(warm)* | `0.57 ms` (`15,114 req/s`) *(warm)* | *skipped (`c = 1` OOM)* | `1,788 ms` (`4.6`, *top*) / `957 ms` (`8.9`, *plays*) |
| **User stats (`c = 1` uncached / `c = 10`)** | `161.2 ms` / `4,258 req/s` *(warm)* | **`106.2 ms`** / **`12,952 req/s`** *(warm)* | `208.3` / `291.3 ms` (`32.0 req/s`, *watch*) | `386.8` / `1,594 ms` (`5.7 req/s`) |
| **Dashboard summary (`c = 1` miss / `c = 10` hit)** | — | — | — | `15.2 ms` / `4.77 ms` (`2,002 req/s`) |
| **Artwork proxy (miss `c = 1` / hit `c = 10`)** | **`4.54 ms`** / `0.42 ms` (`17,064 req/s`) | `4.65 ms` / **`0.45 ms` (`18,113 req/s`)** | — | — |

*¹ Tracearr imported over HTTP from a `4 GiB` source Tautulli helper container so Tautulli's `512 MiB` cap would not crash the export; Tracearr's own app container remained strictly capped at `2 vCPU / 512 MiB`.*
*² Sampled on a freshly started Tautulli container before heavy stats queries ran; any `get_home_stats` call immediately `OOMKill`s (`exit 137`) at `512 MiB`.*

- **1M limits & scaling recommendation:**
  - **≤ 100k plays:** Both **Miru SQLite** and **Miru PostgreSQL** run effortlessly inside `512 MiB` RAM with single-digit millisecond uncached history and all-time stats.
  - **200k–1M+ plays:** **Miru SQLite** now completes every 1M workload cleanly inside `202–240 MiB` RAM (`1.41 s` cold start, `2,533 req/s` p.1 history, `4.51 ms` all-time stats, zero timeouts — **12.9× less stack RAM** than Tracearr), while **Miru PostgreSQL 17** (`183.7 MiB` app / `403.2 MiB` stack) remains the recommended engine above `~200k` plays for **16× faster 1M imports** (`2.8 min` vs. `45.9 min`), **16× faster filtered title search** (`103.2` vs. `6.4 req/s`), and faster uncached `30d` stats (`1.93 s` vs. `3.56 s`). At 1M plays under `512 MiB`, **Tautulli** `OOMKill`s on both `30d` and `all` `get_home_stats` and drops to `44.3 s` (`0.2 req/s`) on concurrent filtered history, while **Tracearr** finishes every query cleanly (beating Miru on cold `30d` stats at `430–997 ms` and serving Redis-backed `/stats/dashboard` in `4.77 ms`) at the cost of a `30.7 min` import (**11.0× slower** than Miru PG), `2.55 GiB` full-stack RAM (**6.5×–12.9× higher**), `14 req/s` history pagination (**130×–181× lower**), and `467–991 ms` uncached all-time stats (**104×–292× slower**).

---

## Reproducing & Comparing Locally

```sh
# Full 4-target comparison at 10k or 100k plays (use TMPDIR=/var/tmp on tmpfs-/tmp hosts)
bun benchmarks/run.mjs --markdown-out=/tmp/bench-report.md
TMPDIR=/var/tmp bun benchmarks/run.mjs --plays=100000 --markdown-out=/tmp/bench-100k.md

# 1M-play Miru scaling run (automatically uses chunked staged uploads > 200 MiB)
TMPDIR=/var/tmp bun benchmarks/run.mjs --targets=miru --suites=import,resources,queries,coldstart --plays=1000000

# Selective target / suite runs
bun benchmarks/run.mjs --targets=miru-sqlite,tracearr --suites=queries,realtime --skip-build

# Render Markdown comparison or diff two runs for regression tracking
bun benchmarks/compare.mjs /tmp/miru-bench-results.json
bun benchmarks/compare.mjs --diff baseline.json current.json
```

See [`benchmarks/README.md`](../benchmarks/README.md) for all CLI flags and prerequisites.
