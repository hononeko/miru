# Miru vs. Tautulli vs. Tracearr Performance Benchmarks

Reproducible side-by-side comparison of **Miru** (Kotlin 2.4 / Ktor 3 / JDK 25 `jlink` + native Rust `libmiru_img.so` on Distroless, tested with both **SQLite** and **PostgreSQL 17**), **Tautulli** (`v2.19.1`, Python / CherryPy, SQLite), and **Tracearr** (`v3.3.0`, Node.js / Fastify, TimescaleDB PG 18 + Redis 8) across **10,000-play** and **100,000-play** shared datasets — plus a **1,000,000-play** Miru scaling run — under identical app container CPU and memory limits (`2 vCPU`, `512 MiB` RAM).

> [!NOTE]
> All benchmarks were run on 2026-12-07 with the modular [`benchmarks/run.mjs`](../benchmarks/run.mjs) Docker + Playwright harness against Tautulli `v2.19.1` (`sha256:96eaa1659`) and Tracearr `v3.3.0` (`sha256:96ad2b887` + `timescale/timescaledb-ha:pg18.4-ts2.29.1` + `redis:8-alpine`):
> - **10,000-play 4-target run:** Miru `main` (`fa9a31bb`, local `amd64` OCI digest `sha256:5c2f875df`).
> - **100,000-play 4-target run & 1,000,000-play Miru scaling run:** Miru `main` (`a8eb28ac`, local `amd64` OCI digest `sha256:b9d68f389`, including FTS5/`pg_trgm` search, chunked rollup reconciliation, pre-compressed stats cache, and sync-time canonical media graph).
>
> Precompressed `.br`/`.gz` static assets, API `gzip` compression (`GZIP_ENABLED=true` enabled on Tracearr for fair direct-access parity), and authentication were enabled on all targets. Large-dataset runs set `TMPDIR=/var/tmp` (NVMe-backed) so bind-mounted databases do not charge `tmpfs` pages against container cgroup limits.

> [!IMPORTANT]
> **Uncached vs. cached transparency:** This suite measures **both** uncached database computation (`c=1`, explicitly invalidating Miru's `StatsResultCache` before every trial and varying timezones to bypass Tracearr's Redis dashboard cache) **and** warm repeated load (`c=1` and `c=10`, 200 requests after 20 warm-up requests). History pagination (page 1, deep page 20, and filtered search) and artwork cache misses are **always uncached** across every target.

---

## Executive Summary

- **18×–24× smaller stack image & lowest stack RAM at 100k plays:** Miru's Distroless image (including the native Rust `libmiru_img.so` transcoder) is **79.5 MiB** compressed / **202.3 MiB** unpacked (`amd64`, vs. `78.7 / 200.4 MiB` on `fa9a31bb`), compared to Tautulli's **72.8 MiB / 296.1 MiB** and Tracearr's **862.6 MiB / 2,358.6 MiB** app image (**1,444.5 MiB / 4,927.1 MiB** full stack with TimescaleDB + Redis). At **10k plays**, Tautulli uses the least RAM (`109–110 MiB` vs. Miru SQLite `206 MiB` / Miru PG stack `261–274 MiB` / Tracearr stack `828–871 MiB`), but at **100k plays** Tautulli climbs to **`470–472 MiB`** while **Miru SQLite holds `227 MiB`** (**2.1× less RAM than Tautulli** and **4.4× less than Tracearr's `987–1,008 MiB` stack**) and **Miru PG's full stack (`408–412 MiB`) uses less RAM than Tautulli alone**.
- **6×–36× higher concurrent uncached history throughput:** Under `c=10` concurrency:
  - **10k plays:** Miru SQLite serves page-1 history at **3.71 ms (`2,467 req/s`)** and deep page-20 at **3.56 ms (`2,608 req/s`)** — **6.3×–6.5×** Tracearr (`379–414 req/s`) and **14×–25.5×** Tautulli (`102–176 req/s`).
  - **100k plays:** Miru SQLite holds **`2,439–2,563 req/s` (`3.46–3.60 ms`)** and Miru PG holds **`1,775–1,907 req/s` (`4.72–4.99 ms`)** — **13×–36×** Tracearr (`190–193 req/s`, `50 ms`) and Tautulli (`70–183 req/s`, `39–143 ms`). On filtered movie title search (`mediaType=movie` + substring), Miru PG hits **`822 req/s` (`11.3 ms`)** and Miru SQLite hits **`264 req/s` (`34.0 ms`)** vs. Tracearr's `159 req/s` (`60.5 ms`) and Tautulli's `2.3 req/s` (`4.20 s`).
- **Constant-time uncached all-time analytics (`2–4 ms` from 10k to 1M plays) & 11k–23k req/s warm stats:** Even with `StatsResultCache` forcibly invalidated before every trial, Miru computes all-time overview stats via Rollups v3 in **`2.15–2.75 ms`** at 10k plays, **`2.82–4.21 ms`** at 100k plays (**57×–99× faster** than Tracearr's `160 ms` top + `119 ms` plays and **472× faster** than Tautulli's `1.33 s`), and **`3.72 ms`** on PostgreSQL at **1,000,000 plays**. Under warm `c=10` load, Miru's pre-gzipped stats cache serves **`11,233–18,411 req/s`** at 100k plays (**`10,398–22,988 req/s`** at 1M plays on PG).
- **2×–3.1× faster local artwork transcoding & ~14k–17.5k req/s cache hits:** Miru's native Rust `libmiru_img.so` transcoder handles cache-miss resizing in **`3.11–4.25 ms`** vs. Tracearr's **`8.53–9.70 ms`** (`sharp`), while L1/L2 cache hits serve **`13,919–17,525 req/s`** (`0.42–0.61 ms` p50).
- **Lightest frontend cold load (`366–370 KiB`) & consistent LCP (`120–132 ms`) at 100k plays:** Miru's Svelte 5 PWA transfers **`369.5 KiB`** uncached at 100k plays (**`132 ms` LCP**, **`27.5 ms` DCL**) — **3.7× lighter** and **2.5× faster LCP** than Tracearr (`1,360.1 KiB` / `328 ms` LCP), and **8.8× faster LCP** than Tautulli, whose server-rendered home page regresses from `180 ms` (10k) to **`1.17 s`** (100k).
- **Fastest cold startup & 3.3×–9.2× faster Tautulli imports:** Miru reaches `/readyz` in **`1.11–1.24 s`** (10k & 100k; **`1.36 s`** on PG at 1M plays) vs. Tautulli (`1.30–1.39 s`) and Tracearr (`1.78–1.82 s`). Direct SQLite streaming imports 10k plays in **`0.94 s`** (SQLite) / **`2.16 s`** (PG) vs. Tracearr's `8.58 s`, and 100k plays in **`13.8–16.2 s`** vs. Tracearr's **`46.4–50.1 s`**.
- **Honest trade-offs:**
  - **10k-play RAM & FCP:** At 10k plays, Tautulli uses roughly half Miru's RAM (`109–110 MiB`) and paints initial text earlier (`40–44 ms` FCP vs. Miru's `96–100 ms`), though Miru wins LCP at both 10k (`120 ms` vs. `180 ms`) and 100k (`132 ms` vs. `1.17 s`), and uses less than half Tautulli's RAM at 100k (`227 MiB` vs. `470 MiB`).
  - **Live start/stop DOM latency & live wire bytes:** Tracearr's undebounced Plex SSE → Socket.io pipeline updates the browser DOM in **`37–64 ms`** (`start`/`stop`) with **`1.3–4.2 KiB`** over 30 s (though `pause` settled at **`2.04 s`**), vs. Miru's intentional `500 ms` burst debounce at **`515–531 ms`** across all transitions (`7.4–8.6 KiB` SSE, still **18× faster** than Tautulli's `9.5 s` poll).
  - **Uncached `30d` overview stats:** Miru's uncached `30d` overview streams per-day hover media lists (`forEachDailyMediaPlay`), making a cold cache miss slower than Tracearr's narrower `top-content`/`plays` endpoints (`26.5–29.6 ms` at 10k, `270–397 ms` at 100k, and `3.00 s` on PG at 1M plays where ~312k plays fall inside 30 days).
  - **SQLite ceiling at 1M plays under 512 MiB RAM:** While Miru SQLite excels through 100k plays, at 1,000,000 plays under a `512 MiB` cap SQLite import slows to `45.2 min` and uncached `30d` overview times out once the DB + FTS5/secondary indexes outgrow the container's page cache. **PostgreSQL is strongly recommended above ~200k–500k plays** (`2.8 min` 1M import, `1.36 s` cold start, `3.72 ms` uncached all-time stats, `2,042–2,393 req/s` history).
  - **Artwork wire size without WebP negotiation:** When HTTP clients omit `Accept: image/webp` (as in the API benchmark), Miru transcodes PNG posters to JPEG (`10.9 KiB`) while Tracearr always outputs WebP (`4.9 KiB`); browsers send `Accept: image/webp` and receive WebP automatically.

---

## Test Environment & Methodology

| Parameter | Value |
| :--- | :--- |
| **Host Hardware** | Intel Core i9-14900K (32 CPUs), 62.5 GiB RAM, Linux `7.3.6-1-cachyos-custom` |
| **Docker Engine** | `29.10.1` (isolated bridge network `miru-bench-net`) |
| **Container Limits** | `--cpus=2 --memory=512m` applied identically to every app container (`miru-sqlite`, `miru-pg`, `tautulli-bench`, `tracearr-bench`); database/cache companions (`postgres:17-alpine`, `timescale/timescaledb-ha:pg18.4-ts2.29.1`, `redis:8-alpine`) run alongside and are summed into **full stack** totals |
| **Miru Versions** | **10k:** `main` `fa9a31bb` (`sha256:5c2f875df`) · **100k & 1M:** `main` `a8eb28ac` (`sha256:b9d68f389`) — Distroless `base-nossl-debian13:nonroot`, 14-module Temurin JDK 25 `jlink`, native Rust `libmiru_img.so`, `-XX:+UseCompactObjectHeaders`, G1GC periodic uncommit, `.br`/`.gz` precompressed web assets, Ktor `Compression` |
| **Tautulli Version** | `ghcr.io/tautulli/tautulli:latest` (`v2.19.1`, `amd64` digest `sha256:96eaa1659`) |
| **Tracearr Version** | `ghcr.io/connorgallopo/tracearr:latest` (`v3.3.0`, `amd64` digest `sha256:96ad2b887`) + `timescale/timescaledb-ha:pg18.4-ts2.29.1` + `redis:8-alpine`, `GZIP_ENABLED=true` |
| **Mock Plex Server** | Local Bun server serving JSON (Miru/Tracearr) & XML (Tautulli), Plex WebSocket `/:/websockets/notifications` (Miru/Tautulli), Plex EventSource SSE `/:/eventsource/notifications` (Tracearr), isolated mock `https://plex.tv` TLS for Tracearr user sync, and deterministic `300×450` PNG posters (`18.4 KiB`) |
| **Datasets** | Deterministic `10,000`-play, `100,000`-play, and `1,000,000`-play datasets across `365` days (`10` users, `300` movies/episodes, mixed Direct Play / Direct Stream / HW & SW Transcode) seeded into Tautulli SQLite and imported (`0` skipped) into Miru SQLite, Miru PostgreSQL 17, and Tracearr |
| **Auth & Compression** | Authentication enabled on all targets (`X-Api-Key` / `miru_session` for Miru, `apikey=` / JWT cookie for Tautulli, Better Auth session cookie for Tracearr). HTTP benchmarks use keep-alive clients sending `Accept-Encoding: gzip, deflate, br` and record both wire and decoded bytes. Tracearr's 1,000 req/min rate limiter is respected via pre-flight window waits (never bypassed). |

---

## 1. Image Footprint & Resource Usage (`10k` vs. `100k` Plays)

Sampled at 1-second intervals for **30 seconds** starting 5 seconds after dataset import (idle), followed immediately by **3 concurrent active streams** (1 Direct Play, 1 Direct Stream, 1 HW Transcode). Values show **`10k` → `100k`** where dataset size affects runtime footprint:

| Workload / Metric | Miru (SQLite) | Miru (PostgreSQL 17) | Tautulli (SQLite) | Tracearr (TimescaleDB + Redis) |
| :--- | :---: | :---: | :---: | :---: |
| **App image — compressed (`amd64`)** | `78.7` → `79.5 MiB` | `78.7` → `79.5 MiB` | **`72.8 MiB`** | `862.6 MiB` |
| **App image — unpacked (`amd64`)** | **`200.4` → `202.3 MiB`** | **`200.4` → `202.3 MiB`** | `296.1 MiB` | `2,358.6 MiB` |
| **Full stack image — compressed (`amd64`)** | `78.7` → `79.5 MiB` | `190.6` → `191.4 MiB` *(+ `111.9` PG)* | **`72.8 MiB`** | `1,444.5 MiB` *(+ `538.5` TS + `43.3` Redis)* |
| **Full stack image — unpacked (`amd64`)** | **`200.4` → `202.3 MiB`** | `604.8` → `606.7 MiB` *(+ `404.4` PG)* | `296.1 MiB` | `4,927.1 MiB` *(+ `2,393.6` TS + `174.8` Redis)* |
| **Idle 30s working set — app (`10k` / `100k`)** | `205.5` / `226.8 MiB` | `180.5` / **`213.1 MiB`** | **`109.3`** / `470.0 MiB` | `240.2` / `219.3 MiB` |
| **Idle 30s working set — full stack (`10k` / `100k`)** | `205.5` / **`226.8 MiB`** | `274.4` / `408.3 MiB` | **`109.3`** / `470.0 MiB` | `871.3` / `1,007.9 MiB` |
| **Idle 30s anon RSS — app (`10k` / `100k`)** | `178.8` / `223.2 MiB` | `178.2` / `210.7 MiB` | **`106.2`** / `462.2 MiB` | `221.9` / **`201.1 MiB`** |
| **Idle CPU % — app median (`10k` / `100k`)** | `0.10%` / `0.10%` | `0.10%` / `0.12%` | **`0.01%`** / **`0.02%`** | `0.07%` / `0.12%` |
| **Active 3-stream working set — app (`10k` / `100k`)** | `206.0` / `227.3 MiB` | `181.1` / `216.3 MiB` | **`110.3`** / `471.5 MiB` | `199.6` / **`197.3 MiB`** |
| **Active 3-stream working set — stack (`10k` / `100k`)** | `206.0` / **`227.3 MiB`** | `261.3` / `411.6 MiB` | **`110.3`** / `471.5 MiB` | `827.6` / `986.6 MiB` |
| **Active 3-stream CPU % — app median (`10k` / `100k`)** | `0.09%` / `0.09%` | `0.10%` / `0.13%` | **`0.02%`** / **`0.02%`** | `0.12%` / `0.12%` |

- **Takeaway:** At `10k` plays, Tautulli uses the least RAM (`109–110 MiB`), while Miru SQLite (`206 MiB`) and Miru PG (`261–274 MiB`) use `3.2×–4.2×` less stack RAM than Tracearr (`828–871 MiB`). At `100k` plays, Tautulli's working set jumps **4.3×** to `470–472 MiB` (nearly hitting the `512 MiB` limit), making **Miru SQLite (`227 MiB`) the lowest-RAM option by >2×** — and even Miru's full PostgreSQL 17 stack (`408–412 MiB`) stays below Tautulli alone and **2.4× below** Tracearr (`987–1,008 MiB`).

---

## 2. Cold Startup & Tautulli Migration Speed (`10k` vs. `100k` Plays)

Cold startup measured across **5 `docker run` trials** per target up to HTTP `200` readiness (`/readyz` for Miru, `/status` for Tautulli, `/api/v1/setup/status` for Tracearr):

| Target / Configuration | Cold Start (`10k` DB) | Cold Start (`100k` DB) | `10k`-Play Import | `100k`-Play Import |
| :--- | :---: | :---: | :---: | :---: |
| **Miru SQLite** | **`1,105.4 ms`** *(1,079–1,168)* | **`1,150.0 ms`** | **`936.5 ms`** *(direct SQLite)* | `13.79–15.32 s` *(direct SQLite)* |
| **Miru SQLite (empty DB + Flyway)** | `1,275.9 ms` *(1,244–1,314)* | `1,310.0 ms` | — | — |
| **Miru PostgreSQL 17 (warm PG)** | `1,196.9 ms` *(1,130–1,265)* | `1,240.0 ms` | `2,159.6 ms` *(direct SQLite)* | **`13.78–16.20 s`** *(direct SQLite)* |
| **Tautulli SQLite** | `1,298.8 ms` *(1,291–1,415)* | `1,394.9 ms` *(1,312–1,427)* | — *(source DB)* | — *(source DB)* |
| **Tracearr (warm TS + Redis)** | `1,778.5 ms` *(1,751–1,788)* | `1,820.0 ms` | `8,578.9 ms` *(Tautulli API)* | `46.45–50.05 s` *(Tautulli API)* |

- **Takeaway:** Cold startup stays flat (`1.15–1.24 s`) from 10k to 100k plays, beating both Tautulli (`1.30–1.39 s`) and Tracearr (`1.78–1.82 s`). Miru imports 10k plays **4.0×–9.2× faster** and 100k plays **~3.3× faster** than Tracearr, with `0` skipped or malformed rows across every run.

---

## 3. Real-Time Responsiveness (`10k` vs. `100k` Plays)

Measured over **5 trials each** for `start`, `pause`, and `stop` triggered by Mock Plex `PlaySessionStateNotification` frames (broadcast simultaneously over Plex WebSocket for Miru/Tautulli and Plex EventSource SSE for Tracearr):

| Stage & Event (median, `10k` / `100k`) | Miru (WS → SSE / DOM) | Tautulli (WS → SQLite / 10s Poll) | Tracearr (SSE → Socket.io / DOM) |
| :--- | :---: | :---: | :---: |
| **Backend reaction — `start`** | `506.3` / `517.0 ms` *(SSE)* | `16.5` / `18.5 ms` *(SQLite row)* | **`8.3`** / `31.1 ms` *(Socket.io)* |
| **Backend reaction — `pause`** | `505.9` / `516.6 ms` *(SSE)* | `16.3` / `19.4 ms` *(SQLite row)* | **`10.1`** / **`6.5 ms`** *(Socket.io)* |
| **Backend reaction — `stop`** | `506.8` / `519.0 ms` *(SSE)* | `16.4` / `18.9 ms` *(SQLite delete)* | **`9.8`** / **`6.5 ms`** *(Socket.io)* |
| **Browser UI DOM — `start`** | `516.7` / `516.9 ms` | `9.50` / `9.52 s` | **`47.0`** / **`64.2 ms`** |
| **Browser UI DOM — `pause`** | **`514.6`** / **`530.5 ms`** | `9.49` / `9.48 s` | `2.04` / `2.04 s` |
| **Browser UI DOM — `stop`** | `516.1` / `518.0 ms` | `9.50` / `9.50 s` | **`36.7`** / **`43.1 ms`** |

- **Architectural comparison:** Real-time latency is independent of library size across all three tools. **Tracearr** forwards Plex SSE events immediately over Socket.io (`37–64 ms` `start`/`stop` DOM, `2.04 s` `pause` DOM). **Miru** applies an intentional `500 ms` burst debounce (`SessionReconciler.DEFAULT_DEBOUNCE_WINDOW`) to coalesce seek/buffer storms before pushing shared pre-encoded SSE frames, delivering consistent **`515–531 ms`** DOM updates across all transitions (**18× faster** than Tautulli's `10 s` browser polling loop).

---

## 4. Query & API Latency (`10k` vs. `100k` Plays)

### Uncached / Cold DB Computation (`c = 1`, `p50 / p99`)

Every row below executes real database computation (no cache hits): Miru's stats rows invalidate `StatsResultCache` before every trial (20 trials), Tracearr's dashboard row varies IANA timezones to miss Redis (20 trials), and all history + Tracearr `top-content`/`plays`/`user` + Tautulli endpoints query their database directly.

| Workload (`c = 1`, `p50 / p99`) | Dataset | Miru SQLite | Miru PostgreSQL 17 | Tautulli SQLite | Tracearr (TimescaleDB) |
| :--- | :---: | :---: | :---: | :---: | :---: |
| **History p.1** *(50 rows)* | `10k` | **`2.74`** / `4.97 ms` | `2.77` / `6.46 ms` | `2.97` / `4.06 ms` | `9.48` / `13.32 ms` |
| | `100k` | `2.48` / `5.34 ms` | **`2.46`** / `5.86 ms` | `5.44` / `6.31 ms` | `34.66` / `39.19 ms` |
| **History deep p.20** *(offset 950 / cursor)* | `10k` | **`2.06`** / `2.69 ms` | `2.33` / `3.14 ms` | `7.87` / `8.80 ms` | `8.82` / `12.07 ms` *(cursor)* |
| | `100k` | **`2.16`** / `3.01 ms` | `2.61` / `5.15 ms` | `11.33` / `12.68 ms` | `35.25` / `39.70 ms` *(cursor)* |
| **History filtered** *(movies + search)* | `10k` | **`2.91`** / `5.54 ms` | `4.70` / `6.23 ms` | `16.31` / `17.09 ms` | `10.96` / `14.16 ms` |
| | `100k` | `15.64` / `19.60 ms` | **`8.80`** / `10.92 ms` | `155.09` / `184.17 ms` | `49.34` / `52.01 ms` |
| **30d overview stats** *(uncached)* | `10k` | `29.59` / `43.28 ms` | `26.47` / `42.18 ms` | `80.02` / `97.10 ms` | `17.80 ms` *(top)* / **`10.92 ms`** *(plays)* |
| | `100k` | `397.27` / `422.42 ms` | `269.89` / `334.54 ms` | `1,269.6` / `1,354.4 ms` | `163.14 ms` *(top)* / **`112.74 ms`** *(plays)* |
| **All-time overview stats** *(uncached)* | `10k` | **`2.15`** / `4.21 ms` | `2.75` / `5.92 ms` | `81.37` / `101.66 ms` | `16.97 ms` *(top)* / `11.97 ms` *(plays)* |
| | `100k` | `4.21` / `13.53 ms` | **`2.82`** / `3.99 ms` | `1,330.4` / `1,441.8 ms` | `160.34 ms` *(top)* / `119.27 ms` *(plays)* |
| **User stats** *(uncached)* | `10k` | **`3.33`** / `5.99 ms` | `3.90` / `5.40 ms` | `1.57` *(watch)* / `1.31 ms` *(player)* | `9.52` / `11.95 ms` |
| | `100k` | `14.52` / `18.83 ms` | **`11.98`** / `18.02 ms` | *—¹* | `59.06` / `63.70 ms` |
| **Dashboard summary** *(Redis miss)* | `10k` / `100k` | — | — | — | `1.98` / `3.44 ms` |
| **Artwork proxy — cache miss** *(20 items)* | `10k` / `100k` | `3.11` / **`4.25 ms`** *(Rust)* | — | **`1.22 ms`** *(10k passthrough)* / *—¹* | `9.70` / `8.53 ms` *(sharp WebP)* |

### Warm / Repeated Single-Client (`c = 1`, `p50 / p99` & `req/s`)

20 warm-up + 200 measured requests (`Miru` stats served from `StatsResultCache`, `Tracearr` `/stats/dashboard` served from Redis; all history and remaining Tracearr/Tautulli endpoints hit DB):

| Workload (`c = 1`) | Dataset | Miru SQLite | Miru PostgreSQL 17 | Tautulli SQLite | Tracearr |
| :--- | :---: | :---: | :---: | :---: | :---: |
| **30d overview stats** | `10k` | **`0.87`** / `2.39 ms` (**`1,028 req/s`**) | `0.93` / `2.41 ms` (`986 req/s`) | `80.02 ms` (`12.2 req/s`) | `17.80 ms` (`56`, *top*) / `10.92 ms` (`90`, *plays*) |
| | `100k` | `0.35` / `0.64 ms` (`2,341 req/s`) | **`0.32`** / `1.25 ms` (**`2,826 req/s`**) | `1,269.6 ms` (`0.8 req/s`) | `163.14 ms` (`6.1`, *top*) / `112.74 ms` (`8.8`, *plays*) |
| **All-time overview stats** | `10k` | **`0.46`** / `1.44 ms` (**`2,020 req/s`**) | `0.49` / `1.88 ms` (`1,850 req/s`) | `81.37 ms` (`12.0 req/s`) | `16.97 ms` (`58`, *top*) / `11.97 ms` (`83`, *plays*) |
| | `100k` | `0.18` / `0.32 ms` (`5,289 req/s`) | **`0.16`** / `0.28 ms` (**`6,223 req/s`**) | `1,330.4 ms` (`0.8 req/s`) | `160.34 ms` (`6.2`, *top*) / `119.27 ms` (`8.4`, *plays*) |
| **User stats** | `10k` | **`0.48`** / `1.29 ms` (**`1,946 req/s`**) | `0.54` / `1.41 ms` (`1,754 req/s`) | `1.57` (`626`) / `1.31 ms` (`671`) | `9.52 ms` (`104 req/s`) |
| | `100k` | **`0.32`** / `0.48 ms` (**`3,073 req/s`**) | `0.33` / `0.63 ms` (`2,985 req/s`) | *—¹* | `59.06 ms` (`16.8 req/s`) |
| **Dashboard summary** *(Redis hit)* | `10k` / `100k` | — | — | — | `0.97 ms` (`1,038`) / `0.87 ms` (`1,127 req/s`) |
| **Artwork proxy — cache hit** | `10k` / `100k` | **`0.22`** (`4,279`) / `0.17 ms` (`4,998 req/s`) | — | `0.64 ms` (`1,333`) / *—¹* | `0.22` (`4,225`) / **`0.15 ms`** (**`6,017 req/s`**) |

*(Warm `c=1` Miru stats throughput jumped ~2.5×–3× between `fa9a31bb` and `a8eb28ac` thanks to pre-serialized, pre-gzipped `StatsResultCache` payloads.)*

### Concurrent Load (`c = 10`, `p50 / p99` & `req/s`)

| Workload (`c = 10`) | Dataset | Miru SQLite | Miru PostgreSQL 17 | Tautulli SQLite | Tracearr |
| :--- | :---: | :---: | :---: | :---: | :---: |
| **History p.1** *(50 rows, uncached)* | `10k` | **`3.71`** / `7.67 ms` (**`2,467 req/s`**) | `4.55` / `10.48 ms` (`1,948 req/s`) | `39.92` / `1,098 ms` (`176 req/s`) | `25.63` / `39.43 ms` (`379 req/s`) |
| | `100k` | **`3.46`** / `7.86 ms` (**`2,439 req/s`**) | `4.72` / `14.66 ms` (`1,907 req/s`) | `38.64` / `1,074 ms` (`183 req/s`) | `50.63` / `74.28 ms` (`190 req/s`) |
| **History deep p.20** *(uncached)* | `10k` | `3.56` / `7.07 ms` (**`2,608 req/s`**) | **`3.39`** / `7.30 ms` (`2,579 req/s`) | `76.55` / `1,155 ms` (`102 req/s`) | `24.09` / `33.88 ms` (`414 req/s`) |
| | `100k` | **`3.60`** / `6.84 ms` (**`2,563 req/s`**) | `4.99` / `10.48 ms` (`1,775 req/s`) | `143.25` / `172.7 ms` (`70.3 req/s`) | `49.94` / `68.15 ms` (`193 req/s`) |
| **History filtered** *(uncached)* | `10k` | **`7.10`** / `10.28 ms` (**`1,363 req/s`**) | `7.18` / `16.19 ms` (`1,184 req/s`) | `379.85` / `438.9 ms` (`26.6 req/s`) | `26.05` / `39.23 ms` (`367 req/s`) |
| | `100k` | `34.04` / `48.84 ms` (`264 req/s`) | **`11.34`** / `23.43 ms` (**`822 req/s`**) | `4,198.5` / `6,031 ms` (`2.3 req/s`) | `60.47` / `79.57 ms` (`159 req/s`) |
| **30d stats** | `10k` | `2.51` / `5.61 ms` (`3,609 req/s`) | **`2.30`** / `5.26 ms` (**`3,801 req/s`**) | `976.8` / `1,578 ms` (`9.7 req/s`) | `22.91 ms` (`405`, *top*) / `14.08 ms` (`663`, *plays*) |
| | `100k` | `0.67` / `2.26 ms` (`11,421 req/s`) | **`0.55`** / `2.23 ms` (**`13,917 req/s`**) | `26,467` / `31,451 ms` (`0.4 req/s`) | `215.76 ms` (`44.1`, *top*) / `135.71 ms` (`71.1`, *plays*) |
| **All-time stats** | `10k` | **`1.05`** / `3.00 ms` (`7,489 req/s`) | `1.13` / `2.23 ms` (**`8,242 req/s`**) | `1,133.6` / `1,817 ms` (`9.1 req/s`) | `23.00 ms` (`411`, *top*) / `13.66 ms` (`680`, *plays*) |
| | `100k` | `0.53` / `2.23 ms` (`16,113 req/s`) | **`0.45`** / `1.32 ms` (**`18,411 req/s`**) | *`ECONNRESET` (>30s)¹* | `204.44 ms` (`46.3`, *top*) / `145.70 ms` (`66.8`, *plays*) |
| **User stats** | `10k` | `1.29` / `2.93 ms` (`6,686 req/s`) | **`1.07`** / `2.89 ms` (**`8,352 req/s`**) | `4.95` (`197`) / `5.38 ms` (`189`) | `24.72` / `65.29 ms` (`360 req/s`) |
| | `100k` | **`0.64`** / `2.78 ms` (**`12,553 req/s`**) | `0.72` / `2.63 ms` (`11,233 req/s`) | *—¹* | `130.11` / `220.72 ms` (`74.9 req/s`) |
| **Dashboard summary** *(Redis hit)* | `10k` / `100k` | — | — | — | `5.20 ms` (`1,885`) / `4.33 ms` (`2,235 req/s`) |
| **Artwork proxy — cache hit** | `10k` / `100k` | **`0.42`** (`17,525`) / `0.61 ms` (`13,919 req/s`) | — | `4.55 ms` (`195`) / *—¹* | `0.71` (`11,601`) / **`0.59 ms`** (**`15,176 req/s`**) |

*¹ At `100k` plays, Tautulli's uncached `get_home_stats` took `26.5 s` p50 (`31.5 s` p99) at `30d c=10` and hit a `>30 s` socket hang-up (`ECONNRESET`) during `all c=10`, aborting Tautulli's remaining `user_stats` and `artwork` query trials.*

### Wire Payload Sizes (`c = 1` Average Wire Bytes, `10k` / `100k`)

| Workload | Miru SQLite | Tautulli | Tracearr |
| :--- | :---: | :---: | :---: |
| **History p.1 (50 rows)** | `4.7` / `4.8 KiB` *(gzip)* | `4.9` / `4.8 KiB` *(gzip)* | `7.0` / `6.7 KiB` *(gzip)* |
| **30d stats** | `5.9` / `6.1 KiB` *(gzip, full overview)* | `3.6` / `3.5 KiB` *(gzip)* | `592`–`608 B` *(top)* + `193`–`198 B` *(plays)* |
| **All-time stats** | `2.6 KiB` → **`976 B`** *(gzip, coarse buckets)* | `3.6` / `3.5 KiB` *(gzip)* | `592`–`608 B` *(top)* + `289`–`294 B` *(plays)* |
| **User stats** | `1.7` / `1.5 KiB` *(gzip, combined)* | `154 B` *(watch)* + `292 B` *(player)* | `1.2` / `1.1 KiB` *(gzip, combined)* |
| **Artwork cache hit** | `10.9 KiB` *(JPEG; WebP on `Accept: image/webp`)* | `18.4 KiB` *(PNG)* | `4.9 KiB` *(WebP)* |

---

## 5. Frontend Load & 30s Live Update Overhead (`10k` vs. `100k` Plays)

Measured in headless Playwright Chromium (`1440×900`, HTTP cache disabled, 5 cold loads per app; live overhead tracks both HTTP and CDP WebSocket frames over 30 s with 3 active streams):

| Metric (median, `10k` / `100k`) | Miru (Svelte 5 SPA) | Tautulli (Mako / jQuery) | Tracearr (React SPA) |
| :--- | :---: | :---: | :---: |
| **Static bundle on disk (gzipped)** | **`433.1` → `443.2 KiB` JS + `20.3 KiB` CSS** | *Server-rendered HTML/static* | `3,844.7 KiB` JS + `78.5 KiB` CSS (`1,361` files) |
| **Cold load requests** | `36` / `37` | `52` / `52` | **`28`** / **`28`** |
| **Cold load wire transfer** | **`366.4`** / **`369.5 KiB`** *(`.br` + WebP)* | `499.4` / `500.0 KiB` *(gzip)* | `1,360.1` / `1,360.1 KiB` *(gzip)* |
| **Script wire transfer** | **`173.8`** / **`177.0 KiB`** | `183.8` / `183.8 KiB` | `1,184.8` / `1,184.8 KiB` |
| **DOMContentLoaded** | **`17.7`** / **`27.5 ms`** | `63.6` / `62.8 ms` | `209.5` / `223.7 ms` |
| **First Contentful Paint (FCP)** | `96` / `100 ms` | **`40`** / **`44 ms`** | `228` / `244 ms` |
| **Largest Contentful Paint (LCP)** | **`120`** / **`132 ms`** | `180 ms` / `1,168 ms` | `324` / `328 ms` |
| **30s live overhead (3 streams)** | `1` SSE / `8.6` / `7.4 KiB` | `3` HTTP polls / `64.8` / `64.8 KiB` | **`4` HTTP + `2` WS (`4.2 KiB`) / `3` HTTP + `7` WS (`1.3 KiB`)** |

- **Takeaway:** At `100k` plays, Miru's Svelte 5 PWA delivers a **3.7× lighter cold load** (`369.5 KiB` vs. `1,360.1 KiB`), **6.7× less initial JavaScript** (`177.0 KiB` vs. `1,184.8 KiB`), **2.5× faster LCP** than Tracearr (`132 ms` vs. `328 ms`), and **8.8× faster LCP** than Tautulli (`1.17 s`, which degrades sharply as `get_home_stats` crosses 1 second).

---

## 6. Scaling to 1,000,000 Plays (Miru SQLite vs. PostgreSQL 17)

To measure Miru's upper scaling envelope (`main` @ `a8eb28ac`, `2 vCPU / 512 MiB` app container limit, `TMPDIR=/var/tmp` NVMe disk, `882.3 MiB` Tautulli SQLite dataset uploaded via Miru's chunked staged upload + async job API, `--shm-size=512m` on `postgres:17-alpine`):

| Metric (`1,000,000` plays) | Miru SQLite | Miru PostgreSQL 17 |
| :--- | :---: | :---: |
| **1M-play Tautulli import** *(0 skipped, 0 malformed)* | `2,709.2 s` *(45.2 min; 1.04 s upload)* | **`169.9 s`** *(2.8 min; ~5,886 plays/s)* |
| **Cold start — 1M DB (median, 5 trials)** | *not reached* | **`1.36 s`** *(min `1.28 s` / max `1.40 s`)* |
| **Idle 30s working set — app / stack** | **`262.6 MiB`** *(174.1 anon)* | `382.1 MiB` *(max `471.7`)* / `673.5 MiB` |
| **Active 3-stream working set — app / stack** | **`293.1 MiB`** *(204.4 anon)* | `406.0 MiB` / `618.0 MiB` |
| **History p.1 (`c = 1` / `c = 10`, uncached)** | `2.26 ms` / `4.87 ms` (`21.0 req/s`*) | **`2.11 ms`** / **`4.20 ms` (`2,042 req/s`)** |
| **History deep p.20 (`c = 1` / `c = 10`, uncached)** | `2.81 ms` *(p95 `1.09 s`)* / `7.17 ms` (`61.4 req/s`) | **`2.63 ms`** / **`3.83 ms` (`2,393 req/s`)** |
| **History filtered (`c = 1` / `c = 10`, uncached)** | `341.3 ms` / `1,284 ms` (`6.6 req/s`) | **`58.34 ms`** / **`89.53 ms` (`107.5 req/s`)** |
| **30d overview stats — uncached (`c = 1`)** | *`ECONNRESET` (timeout under 512 MiB cap)* | `2,998.6 ms` *(p99 `3,927 ms`, ~312k 30d rows)* |
| **All-time overview stats — uncached (`c = 1`)** | *not reached* | **`3.72 ms`** *(p95 `4.21` / p99 `4.61 ms`)* |
| **User stats — uncached (`c = 1`)** | *not reached* | **`100.43 ms`** *(p95 `103.9` / p99 `104.0 ms`)* |
| **Warm `c = 10` stats (30d / all-time / user)** | *not reached* | **`10,398` / `22,988` / `13,038 req/s`** (`0.36–0.73 ms`) |
| **Artwork proxy (miss `c = 1` / hit `c = 10`)** | — | **`5.18 ms`** / **`0.58 ms` (`13,882 req/s`)** |

*\*`miru_sqlite_history_c10` had `4.87 ms` p50 / `11.93 ms` p99, but a single ~9 s tail stall dragged aggregate RPS down to `21.0 req/s`.*

- **Scaling recommendation:**
  - **≤ 100k plays:** Both **SQLite** and **PostgreSQL** run effortlessly inside `512 MiB` RAM with single-digit millisecond uncached history and all-time stats.
  - **200k–1M+ plays:** Use **PostgreSQL 17** (ideally with `768 MiB–1 GiB` app container RAM for comfortable headroom above the `382–406 MiB` post-import RSS). PostgreSQL keeps 1M-play imports under 3 minutes, cold starts at `1.36 s`, uncached history above `2,000 req/s`, and uncached all-time analytics at `3.72 ms`.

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
