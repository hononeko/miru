# Miru vs. Tautulli vs. Tracearr Reproducible Benchmarks

This directory contains a modular, containerized benchmark harness comparing **Miru** (SQLite and PostgreSQL 17) against **Tautulli** (`ghcr.io/tautulli/tautulli:latest`) and **Tracearr** (`ghcr.io/connorgallopo/tracearr:latest` + `timescale/timescaledb-ha:pg18.4-ts2.29.1` + `redis:8-alpine`) across seven suites:

1. **Image footprint (`images`)**: Compressed and unpacked `amd64` sizes for both individual app containers and full stacks (app + companion DB/Redis).
2. **Data migration (`import`)**: Shared 10,000-play Tautulli dataset import speed into Miru (SQLite & PostgreSQL) and Tracearr.
3. **Resource usage (`resources`)**: 30-second idle and 3-stream active working set, cgroup `anon` RSS, and CPU % for both app containers and full stacks.
4. **Query & API latency (`queries`)**: Uncached DB computation (`c=1` with explicit cache invalidation / unique timezones) plus warm repeated load (`c=1` and `c=10`, p50/p95/p99, req/s, wire bytes, and `Content-Encoding`) across page-1 history, deep page-20 / cursor history, filtered search history, 30d & all-time overview stats, user stats, and artwork proxy cache miss vs. hit.
5. **Real-time backend propagation (`realtime`)**: Stream `start` / `pause` / `stop` propagation from Mock Plex (WebSocket + Plex EventSource SSE) to Miru SSE, Tautulli SQLite, and Tracearr Socket.io (`5` trials each).
6. **Frontend load & live overhead (`frontend`)**: Static bundle size, Playwright Chromium cold-load FCP/LCP/DCL/transfer size, live DOM propagation, and 30-second live update traffic (tracking both HTTP and CDP WebSocket frames).
7. **Cold startup (`coldstart`)**: 5 cold `docker run` trials per target up to readiness (`/readyz`, `/status`, `/api/v1/setup/status`).

## Prerequisites

- [Docker](https://docs.docker.com/) (Engine + CLI)
- [Bun](https://bun.sh/) (`>= 1.4`)
- `openssl` (generates an ephemeral self-signed TLS cert for isolated mock `plex.tv` inside `miru-bench-net`)
- Playwright Chromium installed under [`../web`](../web/) (`cd web && bun install && bunx playwright install chromium`)

## Structure

- `run.mjs` — CLI orchestrator with `--targets`, `--suites`, `--plays`, `--miru-image`, `--skip-build`, `--resume`, `--out`, and `--markdown-out`.
- `compare.mjs` — Standalone Markdown report and run-to-run regression diff CLI (`--diff baseline.json current.json`).
- `mock-plex.mjs` — Content-negotiating HTTP/HTTPS + WebSocket + Plex EventSource SSE Mock Plex server (JSON for Miru/Tracearr, XML for Tautulli, deterministic `300×450` PNG artwork).
- `seed-tautulli-db.mjs` — Deterministic N-play Tautulli SQLite dataset generator (365 days, 10 users, 300 titles, mixed play decisions).
- `frontend-bench.mjs` — Playwright Chromium cold-load, live DOM propagation, and 30s live-overhead (HTTP + WebSocket) probe across Miru, Tautulli, and Tracearr.
- `lib/` — Shared CLI config (`config.mjs`), Docker/resource helpers (`docker.mjs`), HTTP wire-byte latency runner (`http-bench.mjs`), and SSE/SQLite/Socket.io real-time watchers (`realtime.mjs`).
- `targets/` — Per-app adapters (`miru.mjs`, `tautulli.mjs`, `tracearr.mjs`).

## Usage

From the repository root:

```sh
# Full 4-target comparison (Miru SQLite + Miru PG + Tautulli + Tracearr)
bun benchmarks/run.mjs --markdown-out=/tmp/bench-report.md

# Compare only Miru SQLite vs Tracearr on queries & realtime using an already-built miru:bench image
bun benchmarks/run.mjs --targets=miru-sqlite,tracearr --suites=queries,realtime --skip-build

# Stress-test Miru SQLite with 50,000 plays
bun benchmarks/run.mjs --targets=miru-sqlite --plays=50000 --suites=import,queries --skip-build

# Benchmark a published Miru image tag
bun benchmarks/run.mjs --targets=miru-sqlite --miru-image=ghcr.io/hononeko/miru:edge

# Resume from a checkpoint file
bun benchmarks/run.mjs --resume --skip-build --out=/tmp/miru-bench-results.json
```

## Comparing & Diffing Results

```sh
# Render a side-by-side Markdown report from any result JSON
bun benchmarks/compare.mjs /tmp/miru-bench-results.json
bun benchmarks/compare.mjs /tmp/miru-bench-results.json --markdown /tmp/report.md

# Diff two runs (e.g., before vs. after a performance PR)
bun benchmarks/compare.mjs --diff /tmp/baseline.json /tmp/current.json
```
