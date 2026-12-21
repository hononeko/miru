# Miru (見る)

[![ghcr.io](https://img.shields.io/github/v/release/hononeko/miru?logo=docker&label=ghcr.io)](https://github.com/hononeko/miru/pkgs/container/miru)
[![Artifact Hub](https://img.shields.io/endpoint?url=https://artifacthub.io/badge/repository/miru)](https://artifacthub.io/packages/search?repo=miru)
[![Tests](https://img.shields.io/endpoint?url=https://hononeko.github.io/miru/badges/tests.json)](https://hononeko.github.io/miru/)
[![Coverage](https://img.shields.io/endpoint?url=https://hononeko.github.io/miru/badges/coverage.json)](https://hononeko.github.io/miru/kover/)
[![Security](https://img.shields.io/endpoint?url=https://hononeko.github.io/miru/badges/security.json)](https://hononeko.github.io/miru/#scans-heading)

Fast, security-hardened media server telemetry, live stream monitor, playback history tracker, and library analytics engine for **Plex**, **Jellyfin**, and **Silo**.

Built with **Kotlin 2.4 / JDK 25**, **Ktor 3**, **Arrow-kt**, a native **Rust** artwork transcoder, and dual **SQLite / PostgreSQL** persistence — bundling an installable **SvelteKit 3 + Svelte 5** PWA and **OpenAPI 3.1** API into an **83.9 MiB** shell-less Distroless container.

[Website](https://hononeko.app/miru/) · [Setup Guide](https://hononeko.app/miru/guide/) · [Migrate from Tautulli](https://hononeko.app/miru/migrate/) · [API Reference](https://hononeko.app/miru/api/) · [Releases](https://github.com/hononeko/miru/releases) · [Container Image](https://github.com/hononeko/miru/pkgs/container/miru) · [Helm Chart](charts/miru/README.md)

## Supported Media Servers

Miru monitors multiple media servers concurrently in a single instance (`MIRU_MAX_MEDIA_SERVERS`, default `10`, up to `50`), uniting streams, history, libraries, and cross-server viewer profiles side by side.

| Media Server | Onboarding & Config | Real-Time Transport | Capabilities |
| :--- | :--- | :--- | :--- |
| **Plex** | Plex PIN OAuth, manual `X-Plex-Token`, or declarative `MEDIA_SERVER_<KEY>_*` / Helm | Native WebSocket + polling fallback | Live activity, history & native per-play history import, users & library-section RBAC, library sync, artwork proxy, stream termination & guardrails, opt-in Tautulli `/api/v2` compat |
| **Jellyfin** | Jellyfin Quick Connect, manual API key, or declarative `MEDIA_SERVER_<KEY>_*` / Helm | Native WebSocket + polling fallback | Live activity, history & native history import (latest play per item), users & library-section RBAC, library sync, artwork proxy, stream termination & guardrails |
| **Silo** | Manual Silo API key or declarative `MEDIA_SERVER_<KEY>_*` / Helm | Native WebSocket (`/api/v2/events/ws`) + polling fallback | Live activity, history & native per-play history import, users & library-section RBAC, library sync, artwork proxy, stream termination & guardrails |

## Key Features

- **Real-time multi-server Live Activity:** Pushes active streams, LAN/WAN bandwidth, and Direct Play / Direct Stream / HW & SW Transcode decisions to browsers over SSE in ~`0.5 s` (with polling fallback and explicit connection/server health), plus manual stream termination with a custom viewer message.
- **Playback history, analytics & Year in Review:** Searchable history with multi-select facet pills, `key:value` shorthand, keyset pagination, and resume-window merging; daily activity charts, 7d/30d hourly heatmaps with drill-down, transcode root-cause breakdowns, seasonal Year in Review ("Wrapped"), and Timely Personal Highlights.
- **Libraries, Bundles, Stale Media & Storage ROI:** Inspect Movies, TV, and Music sections by resolution, video/audio codec, and growth snapshots; group shared-storage sections across servers into deduplicated **Library Bundles**; and surface unwatched content with the Stale Media cleanup report (CSV export) and Storage ROI insights.
- **Opt-in Seerr integration (`ENABLE_SEERR_INTEGRATION=true`):** Connect Overseerr, Jellyseerr, or Seerr with AES-256-GCM encrypted API keys and scheduled request sync to power **Zombie Requests** hygiene (unwatched requested media + reclaimable storage + CSV export), **Request-to-Play Funnel** analytics (conversion stages, time-to-first-play distribution, and requester leaderboard), browser deep-links (`externalUrl` with opt-in viewer visibility) & RBAC-scoped requester provenance in media details, and a strictly personal **"Your Requests"** follow-through card on `/profile`.
- **Automated stream guardrails:** Built-in 4K transcode, paused-timeout, and per-user concurrent-stream policies running in dry-run **Warn** or **Enforce** mode with a full termination audit log.
- **Scoped accounts, unified users & OIDC:** Local Argon2id accounts, native OIDC (`PKCE S256` with group-to-role sync and verified-email linking), SHA-256 API keys, or `AUTH_MODE=none`; link Plex, Jellyfin, and Silo profiles per viewer with fail-closed per-user and library-section RBAC.
- **History import & migration (Media Server, Tautulli & Tracearr):** Backfill watch history directly from connected **Plex** (per-play log), **Silo** (per-play log with full telemetry), or **Jellyfin** (stock `UserData` latest play per item) servers via **Admin → Import** or `miru import server` CLI — complete with pre-flight readiness checks (deep sync & cross-server user linking), dry-run previews with per-user breakdowns, and two-tier cross-server semantic deduplication (canonical viewer + canonical media entity + time window). Also includes idempotent **Tautulli** SQLite (browser-gzipped chunked UI uploads up to `1 GiB` or CLI) and **Tracearr** Public API v2 importers.
- **Ecosystem integrations & observability:** Opt-in per-Plex-server Tautulli `/tautulli/<slug>/api/v2` compatible subset for **Kometa**, **Seerr**, **Maintainerr**, **Homepage**, **Homarr**, and **Home Assistant**; 30+ HMAC-SHA256 signed outbound webhook events with cooldowns and delivery logs; versioned OpenAPI 3.1 REST API; and opt-in Prometheus `/metrics` with a bundled Grafana dashboard.
- **Small & ops-native:** Zero-dependency SQLite out of the box (with zero-downtime `VACUUM INTO` hot backups, `PRAGMA quick_check` verification, scheduled retention pruning, and optional streaming AES-256-GCM encrypted S3 off-site uploads) or PostgreSQL (with advisory-lock leader election for zero-downtime Kubernetes rolling updates), local Rust/FFM WebP/JPEG artwork transcoding with L1/L2 LRU caching, multi-arch (`amd64`/`arm64`) Distroless image, and official OCI Helm chart.

## Screenshots

### Desktop — Live Activity

![Miru desktop dashboard showing a live Jellyfin 4K stream starting alongside active Plex and Silo streams, with animated bandwidth, stream delivery breakdown, active session cards, and recently watched plays](docs/screenshots/dashboard_web.webp)

### Mobile PWA — Dark & Light Themes

<p align="center">
  <img src="docs/screenshots/dashboard_mobile_dark.png" alt="Miru mobile PWA dark theme showing Live Activity summary cards and active Plex, Jellyfin, and Silo streams" width="280" />
  <img src="docs/screenshots/dashboard_mobile_light.png" alt="Miru mobile PWA light theme showing Live Activity summary cards and active Plex, Jellyfin, and Silo streams" width="280" />
</p>

## Quick Deployment

Multi-arch (`amd64`, `arm64`) container images are published at [`ghcr.io/hononeko/miru`](https://github.com/hononeko/miru/pkgs/container/miru) with exact (`X.Y.Z`), floating SemVer (`X`, `X.Y`), and `latest` tags (port `8080`, SQLite in `/data` or PostgreSQL via `DB_ENGINE=postgres`).

### Docker Compose

Download the version-pinned `docker-compose.yml` from the [latest GitHub Release](https://github.com/hononeko/miru/releases/latest) (or copy [`docs/docker-compose.yml`](docs/docker-compose.yml) to track compatible `2.x` releases via `:2`), generate two 32+ character secrets, and start:

```sh
curl -fsSLO https://github.com/hononeko/miru/releases/latest/download/docker-compose.yml
cat > .env <<EOF
AUTH_SESSION_SECRET=$(openssl rand -base64 48)
MIRU_ENCRYPTION_KEY=$(openssl rand -base64 48)
EOF
docker compose up -d
```

Open <http://localhost:8080>, complete first-run admin setup, and connect one or more **Plex**, **Jellyfin**, or **Silo** servers from **Admin → Servers** — or declare them via `MEDIA_SERVER_<KEY>_TYPE` (`plex`, `jellyfin`, or `silo`), `MEDIA_SERVER_<KEY>_URL`, and `MEDIA_SERVER_<KEY>_TOKEN`.

Keep `.env` (especially `MIRU_ENCRYPTION_KEY`) stable across container recreates and upgrades so stored server credentials remain readable. To opt out of the default daily anonymous version ping (`installationId` + `version` only), set `DO_NOT_TRACK=1` or `TELEMETRY_ENABLED=false` — see [Anonymous Analytics & Telemetry](#anonymous-analytics--telemetry).

> [!IMPORTANT]
> **Upgrading from Miru 1.x to 2.0+?** Read [`docs/upgrading/2.0.md`](docs/upgrading/2.0.md) first — Miru 2.0 removes legacy `PLEX_*`/`JELLYFIN_*` env vars, Helm `plex.*`/`jellyfin.*` values, bare `/api/v2` Tautulli routes (now `/tautulli/<slug>/api/v2`), and `/api/v1/admin/{plex,jellyfin}/status`.

### Kubernetes (Helm)

Install the official OCI Helm chart (`restricted` Pod Security Standard defaults, optional Gateway API `HTTPRoute`, Ingress, `NetworkPolicy`, `ServiceMonitor`, and Grafana dashboard):

```sh
kubectl create namespace miru
kubectl label namespace miru pod-security.kubernetes.io/enforce=restricted
helm install miru oci://ghcr.io/hononeko/charts/miru \
  --namespace miru \
  --set auth.sessionSecret="$(openssl rand -base64 48)" \
  --set security.encryptionKey="$(openssl rand -base64 48)"
```

See [`charts/miru/README.md`](charts/miru/README.md) for PostgreSQL, `existingSecret`, declarative `mediaServers.servers[]`, OIDC, and zero-downtime `leaderElection` values.

## Performance

Benchmarked side-by-side against **Tautulli v2.19.1** and **Tracearr v3.3.0** (TimescaleDB + Redis) across shared **10,000-** and **100,000-play** datasets (`2 vCPU / 512 MiB` app container limits, Mock Plex HTTP + WebSocket + SSE server). Table shows **100,000-play** results (`10k → 100k` where dataset size affects footprint):

| Metric | Miru (SQLite) | Miru (PostgreSQL 17) | Tautulli (SQLite) | Tracearr (TS + Redis) |
| :--- | :---: | :---: | :---: | :---: |
| **Stack image (`amd64`, comp. / unpacked)** | `83.9` / **`211.6 MiB`** | `198.5` / `630.3 MiB` | **`72.8`** / `296.1 MiB` | `1,444.5` / `4,927.1 MiB` |
| **Idle stack RAM (`10k` / `100k`)** | `212.0` / **`193.9 MiB`** | `279.2` / `396.4 MiB` | **`109.3`** / `470.0 MiB` | `871.3` / `1,007.9 MiB` |
| **Cold start (`100k`) / `100k` Tautulli import** | **`1.32 s`** / **`13.53 s`** | `1.41 s` / `21.24 s` | `1.39 s` / — | `1.82 s` / `46.5–50.1 s` |
| **Live UI latency** *(start / pause / stop)* | `531` / **`529`** / `528 ms` | — | `9.5 s` *(10s poll)* | **`64 ms`** / `2.04 s` / **`43 ms`** |
| **Cold-load wire / JS / LCP** *(uncached, `100k`)* | **`374.9`** / **`181.1 KiB`** / **`96 ms`** | — | `500.0` / `183.8 KiB` / `1.17 s` | `1,360.1` / `1,184.8 KiB` / `328 ms` |
| **History p.1 (`c=10`, uncached)** | **`3.67 ms`** (`2,548 req/s`) | `5.02 ms` (`1,784 req/s`) | `38.6 ms` (`183 req/s`) | `50.6 ms` (`190 req/s`) |
| **History deep p.20 (`c=10`, uncached)** | `4.43 ms` (**`2,086 req/s`**) | **`4.35 ms`** (`2,018 req/s`) | `143.3 ms` (`70.3 req/s`) | `49.9 ms` (`193 req/s`) |
| **History filtered (`c=10`, uncached)** | `37.5 ms` (`261 req/s`) | **`11.0 ms`** (`857 req/s`) | `4,199 ms` (`2.3 req/s`) | `60.5 ms` (`159 req/s`) |
| **All-time stats (uncached `c=1` / warm `c=10`)** | `4.26` / `0.61 ms` (`14,664 req/s`) | **`3.02`** / **`0.57 ms`** (`16,208 req/s`) | `1,330 ms` / `>30 s` *(timeout)* | `160.3` / `204.4 ms` (`46.3 req/s`) |
| **Artwork proxy (miss `c=1` / hit `c=10`)** | **`3.61 ms`** *(Rust)* / **`0.49 ms`** (`15,261 req/s`) | — | *—* | `8.53 ms` *(sharp)* / `0.59 ms` (`15,176 req/s`) |

At **100k plays**, Miru delivers **11×–30× higher concurrent uncached history throughput**, **40×–441× faster uncached all-time analytics**, and **2.4×–5.2× lower full-stack RAM** than Tautulli and Tracearr, while shipping a **17× smaller** compressed stack image and **3.6× lighter** cold-loaded UI than Tracearr. On **1,000,000 plays**, both Miru backends complete every workload inside `512 MiB` RAM — Miru SQLite holds `202 MiB` idle RAM, `1.41 s` cold start, `2,533 req/s` page-1 history, and `4.51 ms` all-time stats, while Miru PostgreSQL 17 imports 1M plays in `2.8 min` (vs. `30.7 min` Tracearr), uses `184 MiB` app / `403 MiB` stack RAM (vs. `2.55 GiB` Tracearr), serves `1,815–1,944 req/s` history (`103.2 req/s` filtered), and computes uncached all-time analytics in `3.39 ms` (vs. `467–991 ms` Tracearr, while Tautulli `OOMKill`s under `512 MiB`).

**Trade-offs:** At 10k plays Tautulli uses less RAM (`109 MiB` vs. Miru SQLite `212 MiB`), Miru's intentional `500 ms` burst debounce trades Tracearr's `43–64 ms` undebounced start/stop pushes for smooth burst coalescing (`pause` is `529 ms` vs. Tracearr's `2.04 s`), uncached 30-day overview stats (`179.5 ms` SQLite / `208.4 ms` PG at 100k) remain Miru's heaviest cold query, and PostgreSQL is recommended above ~200k plays — see [`docs/benchmarks.md`](docs/benchmarks.md) for full 10k, 100k, and 1M results, methodology, and reproducible harness commands.

## Security

Miru isolates media server credentials, sessions, and outbound fetches behind a hardened Ktor API boundary:

- **Auth, rate limiting & RBAC:** BouncyCastle **Argon2id** (`Semaphore(4)` concurrency cap, zeroized `CharArray`, constant-time timing parity), bounded per-IP/per-account rate limiting (`429` + `Retry-After`), proxy-aware `Secure` + `HttpOnly; SameSite=Lax` HMAC-SHA256 session cookies, native **OIDC (PKCE `S256`)** with asymmetric JWS allowlists and verified-email linking, SHA-256 hashed API keys, and fail-closed per-user & library-section RBAC across history, stats, SSE, metadata, and artwork.
- **Zero credential exposure:** Stored Plex tokens, Jellyfin API keys, Silo API keys, Seerr API keys, S3 backup credentials, and outbound webhook secrets are encrypted at rest with record-bound **AES-256-GCM** (`MIRU_ENCRYPTION_KEY`), with optional client-side streaming AES-256-GCM (`MIRUENC1`) encryption for off-site SQLite backups; declarative `MEDIA_SERVER_<KEY>_TOKEN` values stay server-side in memory, secrets are redacted in logs/`toString()`, and errors return RFC 7807 Problem Details without stack traces.
- **Headers, SSRF & parser hardening:** Global HTTP security headers (`nosniff`, `DENY`, strict API/SPA **CSP** with startup SHA-256 script hashes), DNS public-IP validation + socket-pinned HTTPS avatar proxy (blocking private/metadata IPs & DNS rebinding), SSRF-filtered **HMAC-SHA256** outbound webhooks, redirect-blocked origin-pinned outbound external integrations (Seerr) and Tracearr Public API v2 imports, XXE-disabled XML parsers, and read-only Tautulli SQLite imports (chunked/compressed up to `1 GiB` by default).
- **Distroless & supply-chain gates:** Digest-pinned shell-less **`distroless/base-nossl-debian13:nonroot`** + 14-module `jlink` JRE + native Rust `libmiru_img.so` (`UID 10001`), read-only rootfs with `--tmpfs /tmp:noexec,nosuid,nodev`, Kubernetes `restricted` PSS + `NetworkPolicy`, blocking **Trivy** `CRITICAL,HIGH` CVE gate, CodeQL `security-extended`, SHA-pinned Actions, and **GitHub Artifact Attestations**.

See [`docs/security.md`](docs/security.md) for the complete source-verified security profile.

## Anonymous Analytics & Telemetry

Miru includes a minimal, opt-out daily version heartbeat so maintainers can see how many active installations exist and which Miru versions (stable, `-rc`, or `edge`) are in use. Both the client sender and the receiver backend live in this repository so you can audit every line.

### What is collected

Once per day (on a deterministic per-install UTC schedule, **never on startup**), Miru sends a single HTTPS `POST` to `https://telemetry.miru.hononeko.app/v1/ping` containing **only** two fields:

```json
{
  "installationId": "550e8400-e29b-41d4-a716-446655440000",
  "version": "2.6.0"
}
```

- **`installationId`**: a randomly generated UUIDv4 persisted in the local `telemetry_state` table — never derived from IP addresses, hostnames, or media servers.
- **`version`**: the running Miru release version (automatically skipped on `dev` builds and in-memory SQLite databases).
- **What is never collected or stored:** no IP addresses, no `User-Agent`, no geolocation headers, no media server URLs or types, no usernames, no library sizes, no playback history, and no tokens. The receiver discards all HTTP request headers, disables Workers invocation logging, and automatically prunes installation IDs unseen for more than 90 days.

### Inspect the source

- **Client logic & opt-out guards:** [`VersionTelemetryService.kt`](miru-core/src/main/kotlin/app/hononeko/miru/service/VersionTelemetryService.kt)
- **Outbound HTTP sender (exact payload):** [`KtorTelemetrySender.kt`](miru-app/src/main/kotlin/app/hononeko/miru/service/KtorTelemetrySender.kt)
- **Scheduled job registration:** [`BuiltInScheduledJobs.kt`](miru-app/src/main/kotlin/app/hononeko/miru/scheduler/BuiltInScheduledJobs.kt)
- **Receiver backend (Cloudflare Worker + D1 schema):** [`telemetry-worker/src/index.ts`](telemetry-worker/src/index.ts) and [`telemetry-worker/migrations/0001_init.sql`](telemetry-worker/migrations/0001_init.sql)

### How to disable

You can disable anonymous telemetry at any time using any of the following (kept completely separate from `UPDATE_CHECK_ENABLED`):

- **Environment variable (Docker / Compose / binary):** set `TELEMETRY_ENABLED=false`
- **Standard Do Not Track flag:** set `DO_NOT_TRACK=1` (or `DO_NOT_TRACK=true`)
- **Helm chart:** pass `--set telemetry.enabled=false` (or set `telemetry.enabled: false` in `values.yaml`)
- **Web UI:** toggle **Anonymous Version Telemetry** off in **Admin → Tasks**

When disabled via `TELEMETRY_ENABLED=false` or `DO_NOT_TRACK=1`, Miru does **not** generate or store an `installationId`, does **not** register the `version_telemetry` scheduled job, and never initializes the telemetry HTTP client.

## Documentation

| Guide | Description |
| :--- | :--- |
| [Setup & Import Guide](https://hononeko.app/miru/guide/) | Interactive Docker Compose, Docker CLI, and Helm manifests plus Media Server, Tautulli & Tracearr import guides |
| [Tautulli Migration Guide](https://hononeko.app/miru/migrate/) | Opt-in `/tautulli/<slug>/api/v2` compatible subset & supported commands for Kometa, Seerr, Maintainerr, Homepage, Homarr & Home Assistant |
| [REST & SSE API Reference](https://hononeko.app/miru/api/) | Interactive OpenAPI 3.1 endpoint directory, authentication, and SSE event stream docs |
| [`docs/integrating.md`](docs/integrating.md) | Developer integration guide for native `/api/v1` (SSE, webhooks, GUID resolution, ranked stats, recipes, Tautulli cheat sheet) |
| [`docs/environment-variables.md`](docs/environment-variables.md) | Every environment variable with defaults and validation rules |
| [`docs/docker-compose.yml`](docs/docker-compose.yml) | Annotated Docker Compose template (SQLite, PostgreSQL, OIDC) |
| [`charts/miru/README.md`](charts/miru/README.md) | Official Kubernetes Helm chart (`restricted` PSS, HTTPRoute, metrics) |
| [`docs/backups.md`](docs/backups.md) | Zero-downtime SQLite hot backups (`VACUUM INTO`), scheduled retention, S3 off-site uploads, and client-side encryption |
| [`docs/tautulli-api.md`](docs/tautulli-api.md) | Setup for Kometa, Seerr, Maintainerr, Homepage, Homarr & Home Assistant |
| [`docs/webhooks.md`](docs/webhooks.md) | Outbound webhook events, JSON payloads, and HMAC-SHA256 verification |
| [`docs/history-filtering.md`](docs/history-filtering.md) | Multi-select facet pills, `key:value` shorthand, and `/api/v1/history` query params |
| [`docs/compatibility.md`](docs/compatibility.md) | SemVer stability guarantees for `/api/v1`, SSE, webhooks, and config |
| [`docs/security.md`](docs/security.md) | Full source-verified security architecture and threat model |
| [`docs/benchmarks.md`](docs/benchmarks.md) | Reproducible 10k / 100k / 1M performance benchmarks and methodology |
| [`docs/upgrading/2.0.md`](docs/upgrading/2.0.md) | Migration guide from Miru 1.x to 2.0+ |
| [`docs/grafana/miru-dashboard.json`](docs/grafana/miru-dashboard.json) | Bundled Grafana dashboard for Prometheus `GET /metrics` (`METRICS_ENABLED=true`, default port `9090`) |

System endpoints: `GET /healthz` (liveness), `GET /readyz` (readiness), `GET /metrics` (opt-in Prometheus metrics), `GET /api/v1/openapi.yaml` (OpenAPI 3.1 contract).

## Development

```sh
git config core.hooksPath .githooks   # enforce Conventional Commits
cp .env.example .env                  # configure local environment
./gradlew check && ./gradlew run      # backend checks & server on :8080
```

The SvelteKit 3 + Svelte 5 PWA lives in [`web/`](web/):

```sh
cd web
bun install
bun run api:gen   # regenerate TypeScript client types from OpenAPI spec
bun run dev       # Vite dev server on :5173 (proxies /api, /healthz, /readyz to :8080)
bun run check && bun run test && bun run build
```

Build and smoke-test the container locally:

```sh
docker build -t miru:local .
docker run --rm -p 8080:8080 --read-only --tmpfs /tmp:noexec,nosuid,nodev \
  -e MEDIA_SERVER_HOME_TYPE=plex \
  -e MEDIA_SERVER_HOME_URL=http://host.docker.internal:32400 \
  -e MEDIA_SERVER_HOME_TOKEN=your-plex-token \
  -e AUTH_MODE=none \
  miru:local
```
