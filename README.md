# Miru (見る)

[![Live Demo](https://img.shields.io/badge/Live_Demo-Try_Miru-e07a2c)](https://demo.miru.hononeko.app "Try the interactive read-only Miru Demo")
[![ghcr.io](https://img.shields.io/github/v/release/hononeko/miru?logo=docker&label=ghcr.io)](https://github.com/hononeko/miru/pkgs/container/miru)
[![Artifact Hub](https://img.shields.io/endpoint?url=https://artifacthub.io/badge/repository/miru)](https://artifacthub.io/packages/search?repo=miru)
[![Tests](https://img.shields.io/endpoint?url=https://hononeko.github.io/miru/badges/tests.json)](https://hononeko.github.io/miru/ "Open full Quality & Test Report")
[![Coverage](https://img.shields.io/endpoint?url=https://hononeko.github.io/miru/badges/coverage.json)](https://hononeko.github.io/miru/kover/ "Browse Kover HTML coverage report")
[![Security](https://img.shields.io/endpoint?url=https://hononeko.github.io/miru/badges/security.json)](https://hononeko.github.io/miru/#scans-heading "View static analysis & CVE scan report")

Fast, security-hardened media server telemetry, live stream monitor, playback history tracker, and library analytics engine for **Plex**, **Jellyfin**, and **Silo** — with opt-in music (**Navidrome**, **OpenSubsonic**) and Live TV (**Plex/Jellyfin Live TV**, **Dispatcharr**) support.

Built with **Kotlin 2.4 / JDK 25**, **Ktor 3**, **Arrow-kt**, a native **Rust** artwork transcoder, and **SQLite / PostgreSQL** persistence — bundling a **SvelteKit 3 + Svelte 5** PWA and **OpenAPI 3.1** API into an **83.9 MiB** Distroless container.

[**Live Demo**](https://demo.miru.hononeko.app) · [Website](https://hononeko.app/miru/) · [Setup Guide](https://hononeko.app/miru/guide/) · [Integrations](https://hononeko.app/miru/integrations/) · [Migrate from Tautulli](https://hononeko.app/miru/migrate/) · [API Reference](https://hononeko.app/miru/api/) · [Releases](https://github.com/hononeko/miru/releases) · [Container Image](https://github.com/hononeko/miru/pkgs/container/miru) · [Helm Chart](charts/miru/README.md) · [Quality Report](https://hononeko.github.io/miru/)

## Screenshots

Try it live in the read-only [**Miru Demo**](https://demo.miru.hononeko.app) *(5 simulated servers — Plex, Jellyfin, Silo, Navidrome & Dispatcharr; wakes in ~6 s when idle)*.

![Miru desktop dashboard showing live Jellyfin, Plex, and Silo streams, bandwidth, stream delivery breakdown, active session cards, and recently watched plays](docs/screenshots/dashboard_web.webp)

<details>
<summary>Mobile PWA — Dark &amp; Light Themes</summary>

<p align="center">
  <img src="docs/screenshots/dashboard_mobile_dark.png" alt="Miru mobile PWA dark theme showing Live Activity summary cards and active Plex, Jellyfin, and Silo streams" width="280" />
  <img src="docs/screenshots/dashboard_mobile_light.png" alt="Miru mobile PWA light theme showing Live Activity summary cards and active Plex, Jellyfin, and Silo streams" width="280" />
</p>

</details>

## Supported Media Servers

Monitor multiple servers concurrently in one instance (`MIRU_MAX_MEDIA_SERVERS`, default `10`, up to `50`). Video servers support live streams, playback history, user & library-section RBAC, library sync, artwork proxying, stream termination, and guardrails; opt-in music servers (`ENABLE_MUSIC=true`) add music telemetry, library sync, artwork proxying, and MusicBrainz (`mbid://`) matching; opt-in Live TV (`ENABLE_LIVE_TV=true`) adds Plex/Jellyfin Live TV and Dispatcharr channel monitoring and Top Channels analytics.

| Media Server | Onboarding & Config | Real-Time Transport | Native History Import | Extras |
| :--- | :--- | :--- | :--- | :--- |
| **Plex** | PIN OAuth, token, or `MEDIA_SERVER_<KEY>_*` / Helm | WebSocket + poll fallback | Per-play log | Opt-in `/tautulli/<slug>/api/v2` compat; Live TV EPG telemetry (`ENABLE_LIVE_TV=true`) |
| **Jellyfin** | Quick Connect, API key, or `MEDIA_SERVER_<KEY>_*` / Helm | WebSocket + poll fallback | Latest play per item (`UserData`) | No Jellyfin plugin required; Live TV EPG telemetry (`ENABLE_LIVE_TV=true`) |
| **Silo** | API key or `MEDIA_SERVER_<KEY>_*` / Helm | WebSocket (`/api/v2/events/ws`) + poll fallback | Per-play log (full telemetry) | Unified `/requests` triage & `/issues` queue (auto-managed `admin:monitor:read` WebSocket key with unscoped admin key) |
| **Navidrome** *(opt-in: `ENABLE_MUSIC=true`)* | Username/password, OpenSubsonic API key, or `MEDIA_SERVER_<KEY>_*` / Helm | Native `/api/events` SSE + poll fallback *(password mode)* | — | Native `/api/*` counts & file sizes, JWT rotation, Web UI deep links, `mbid://` GUIDs |
| **OpenSubsonic** *(opt-in: `ENABLE_MUSIC=true`)* | API key, username/password (salted MD5), or `MEDIA_SERVER_<KEY>_*` / Helm | Polling (`getNowPlaying` + staleness finalizer) | — | Works with Gonic, Airsonic-Advanced, Ampache, LMS, Funkwhale, etc.; `mbid://` GUIDs |
| **Dispatcharr** *(opt-in: `ENABLE_LIVE_TV=true`)* | API key (`X-API-Key`, auto-revoked on disconnect), username/password (JWT), or `MEDIA_SERVER_<KEY>_*` / Helm | WebSocket (`/ws/`, JWT mode) + `/proxy/stats/` & `/proxy/ts/status` polling | — | Combined Live TV, VOD & catch-up EPG monitoring, VOD poster & channel logo proxying, user roster & hybrid attribution, stream termination, Top Channels analytics |

## Key Features

- **Real-time multi-server Live Activity & guardrails:** Sub-second SSE stream updates (~`0.5 s`) with LAN/WAN bandwidth and Direct Play / Direct Stream / HW & SW Transcode telemetry, manual stream termination, and built-in **Warn / Enforce** guardrails (4K transcodes, paused timeouts, concurrent-stream caps) with audit logging.
- **Playback history, transcode root-cause engine & Year in Review:** Searchable history with multi-select facets, `key:value` shorthand, and keyset pagination; daily activity charts, 7d/30d hourly heatmaps, seasonal Year in Review, and Timely Personal Highlights. Every non-Direct-Play session is classified by primary and contributing cause across **9 transcode root-cause categories** (`subtitle_burn_in`, `hdr_tone_mapping`, `resolution_or_bitrate`, `video_codec`, `audio_channels`, `audio_codec`, `subtitle_transcode`, `container_remux`, `other`) — combining explicit **Jellyfin** & **Silo** `TranscodeReasons` with deterministic **Plex** source-vs-output session telemetry diffing (without parsing Plex `MDE` log files) to surface HW vs. CPU splits, player attribution, affected formats, plain-English takeaways, `GET /api/v1/stats/transcode-causes`, and clickable `cause:` / `transcodeCause` history filters ([`docs/history-filtering.md`](docs/history-filtering.md)).
- **Libraries, Bundles, Stale Media, Requests & Reported Issues:** Codec/resolution breakdowns, growth snapshots, cross-server **Library Bundles**, Stale Media cleanup (CSV export), Storage ROI, unified **Silo** + opt-in **Seerr** (`ENABLE_SEERR_INTEGRATION=true`) media requests (`/requests` triage queue with inline approve/decline/retry/cancel, **Zombie Requests**, **Request-to-Play Funnel**, media provenance deep-links, and personal request tracking), and unified **Reported Issues** (`/issues` queue with playback-history correlation and Media Details open-issues card).
- **Notifications & Web Push (VAPID):** Real-time in-app toasts, opt-in background browser alerts, and RFC 8291/8292 encrypted **Web Push** for closed & mobile PWAs — governed by an admin instance-wide issuance policy (**Admin → Notifications**) and per-account preferences (**Settings → Notifications**) across new/failed/available requests, reported issues, scheduled job failures, backups, imports, and library syncs.
- **History import & cross-server deduplication:** Backfill directly from connected **Plex**, **Silo**, or **Jellyfin** servers (`Admin → Import` or `miru import server`), or migrate from **Tautulli** (zero-file live HTTP API v2 import for users/timestamps/durations/players/decisions, or lossless `tautulli.db` SQLite upload up to `1 GiB` / CLI for full codec and hardware-transcode metadata) and **Tracearr** Public API v2 — with pre-flight readiness checks, dry-run previews, and two-tier cross-server semantic deduplication.
- **Scoped accounts & RBAC:** Argon2id local accounts, native **OIDC (`PKCE S256`)** with group-to-role sync and verified-email linking, SHA-256 API keys, or `AUTH_MODE=none`; link profiles across servers — including [opt-in passwordless self-service linking](https://hononeko.app/miru/guide/#self-linking) via Plex PIN OAuth, Jellyfin Quick Connect, and Silo Device Login — with fail-closed per-user and library-section RBAC.
- **Ecosystem & observability:** Opt-in per-Plex-server `/tautulli/<slug>/api/v2` subset for **Kometa**, **Seerr**, **Maintainerr**, **Homepage**, **Homarr**, and **Home Assistant**; 30+ HMAC-SHA256 signed webhooks; versioned OpenAPI 3.1 API; and opt-in Prometheus `/metrics` with a bundled Grafana dashboard.
- **Ops-native footprint:** Zero-dependency SQLite out of the box (with `VACUUM INTO` hot backups, `PRAGMA quick_check`, and optional AES-256-GCM encrypted S3/R2/B2 uploads) or PostgreSQL (with HA advisory-lock leader election), local Rust artwork transcoding, multi-arch Distroless image, and official OCI Helm chart.

## Quick Deployment

Multi-arch (`amd64`, `arm64`) images are published at [`ghcr.io/hononeko/miru`](https://github.com/hononeko/miru/pkgs/container/miru) (`X.Y.Z`, `X.Y`, `X`, `latest`; port `8080`). For interactive manifests (SQLite, PostgreSQL, Docker CLI, Unraid, Helm), see the [Setup Guide](https://hononeko.app/miru/guide/).

### Docker Compose

```sh
curl -fsSLO https://github.com/hononeko/miru/releases/latest/download/docker-compose.yml
cat > .env <<EOF
AUTH_SESSION_SECRET=$(openssl rand -base64 48)
MIRU_ENCRYPTION_KEY=$(openssl rand -base64 48)
EOF
docker compose up -d
```

Open <http://localhost:8080>, complete first-run setup, and connect servers under **Admin → Servers** (or declaratively via `MEDIA_SERVER_<KEY>_{TYPE,URL,TOKEN}`). Keep `MIRU_ENCRYPTION_KEY` stable across upgrades so encrypted credentials stay readable.

> [!IMPORTANT]
> **Upgrading from Miru 1.x to 2.0+?** Read [`docs/upgrading/2.0.md`](docs/upgrading/2.0.md) first for removed 1.x env vars, Helm values, and `/tautulli/<slug>/api/v2` routing changes.

### Unraid (Community Apps)

Install **Miru** from Unraid **Community Apps** (template repo: [`hononeko/unraid-templates`](https://github.com/hononeko/unraid-templates), tracking `ghcr.io/hononeko/miru:2` with `--user 99:100`):

1. Create and own the host appdata folder before first start so Docker does not auto-create it as `root`:
   ```sh
   mkdir -p /mnt/user/appdata/miru && chown 99:100 /mnt/user/appdata/miru
   ```
2. **Bypass Unraid FUSE (`shfs`) for SQLite WAL:** enable **Exclusive Access** on your `appdata` share (Unraid 6.12+) or set **Data Path** to a direct cache pool path (for example `/mnt/cache/appdata/miru`).
3. Generate and paste two 32+ character secrets (`openssl rand -base64 48`) into `MIRU_ENCRYPTION_KEY` and `AUTH_SESSION_SECRET`, then apply. Download `0600` SQLite backups directly from **Admin → Backups** (or configure encrypted off-site S3/R2/B2 backups).

### Kubernetes (Helm)

```sh
kubectl create namespace miru
kubectl label namespace miru pod-security.kubernetes.io/enforce=restricted
helm install miru oci://ghcr.io/hononeko/charts/miru \
  --namespace miru \
  --set auth.sessionSecret="$(openssl rand -base64 48)" \
  --set security.encryptionKey="$(openssl rand -base64 48)"
```

See [`charts/miru/README.md`](charts/miru/README.md) for PostgreSQL, `existingSecret`, declarative `mediaServers.servers[]`, OIDC, and `leaderElection`.

## Performance

Side-by-side **100,000-play** benchmarks under identical `2 vCPU / 512 MiB` app limits (full 10k, 100k, and 1M results, trade-offs, and harness in [`docs/benchmarks.md`](docs/benchmarks.md) and on [hononeko.app/miru](https://hononeko.app/miru/#benchmarks)):

| Metric (100k plays) | Miru (SQLite) | Miru (PostgreSQL 17) | Tautulli (SQLite) | Tracearr (TS + Redis) |
| :--- | :---: | :---: | :---: | :---: |
| **Stack image (`amd64`, comp. / unpacked)** | `81.7` / **`206.7 MiB`** | `196.3` / `625.4 MiB` | **`72.8`** / `296.1 MiB` | `1,444.5` / `4,927.1 MiB` |
| **Idle stack RAM** | **`216.7 MiB`** | `405.0 MiB` | `470.0 MiB` | `1,007.9 MiB` |
| **History p.1 (`c=10`, uncached)** | **`3.75 ms`** (`2,511 req/s`) | `5.07 ms` (`1,763 req/s`) | `38.6 ms` (`183 req/s`) | `50.6 ms` (`190 req/s`) |
| **30d / All-time stats (`c=1` uncached)** | `6.09` / `4.71 ms` | **`5.13`** / **`3.25 ms`** | `1,270` / `1,330 ms` | `113–163` / `119–160 ms` |
| **Cold-load UI (wire / JS / LCP)** | **`429.2`** / `216.5 KiB` / **`112 ms`** | — | `500.0` / **`183.8 KiB`** / `1.17 s` | `1,360` / `1,185 KiB` / `328 ms` |

At **1,000,000 plays**, both Miru backends finish every workload inside `512 MiB` app RAM (`202 MiB` SQLite / `403 MiB` PG stack vs. `2.55 GiB` Tracearr; Tautulli `OOMKill`s), with PostgreSQL recommended above ~200k plays.

## Security

- **Auth & RBAC:** Argon2id password hashing, bounded rate limiting, `HttpOnly; SameSite=Lax` HMAC-SHA256 cookies, OIDC (`PKCE S256`), SHA-256 API keys, and fail-closed per-user & library-section RBAC.
- **Secrets at rest:** Record-bound **AES-256-GCM** encryption for stored tokens, Seerr/S3 keys, and webhook secrets, plus optional client-side `MIRUENC1` encrypted S3 backups and automatic log redaction.
- **Boundary hardening:** SHA-256 CSP, DNS-pinned SSRF protection on avatars and webhooks, origin-pinned outbound clients, XXE-disabled XML parsing, and bounded read-only imports.
- **Runtime & supply chain:** Digest-pinned shell-less Distroless container (`UID 10001`), read-only rootfs, Kubernetes `restricted` PSS, Trivy `CRITICAL,HIGH` CVE gate, CodeQL, and GitHub Artifact Attestations.

See [`docs/security.md`](docs/security.md) for the full source-verified security profile.

## Anonymous Analytics & Telemetry

Miru sends one daily anonymous version ping (never on startup; skipped on dev builds and in-memory DBs) via `POST https://telemetry.miru.hononeko.app/v1/ping` containing only `{"installationId": "<random-uuid>", "version": "<version>"}`. No IPs, headers, server URLs, usernames, or history are collected; the receiver discards all headers and prunes IDs after 90 days.

- **Audit the code:** [`VersionTelemetryService.kt`](miru-services/src/main/kotlin/app/hononeko/miru/service/VersionTelemetryService.kt) · [`KtorTelemetrySender.kt`](miru-app/src/main/kotlin/app/hononeko/miru/service/KtorTelemetrySender.kt) · [`telemetry-worker/`](telemetry-worker/src/index.ts)
- **Disable anytime:** set `DO_NOT_TRACK=1` or `TELEMETRY_ENABLED=false`, Helm `--set telemetry.enabled=false`, or toggle **Anonymous Version Telemetry** off in **Admin → Tasks** (separate from `UPDATE_CHECK_ENABLED`).

## Documentation

| Guide | Description |
| :--- | :--- |
| [Setup & Import Guide](https://hononeko.app/miru/guide/) | Interactive Docker Compose, Docker CLI, Unraid, and Helm manifests plus Media Server, Tautulli & Tracearr import guides |
| [Post-Install Integrations](https://hononeko.app/miru/integrations/) | Silo Instant Sync Webhooks, Miru Companion Plugin (`silo-plugin-miru`), Seerr requests & issues, and outbound webhooks |
| [Tautulli Migration Guide](https://hononeko.app/miru/migrate/) | Opt-in `/tautulli/<slug>/api/v2` compatible subset for Kometa, Seerr, Maintainerr, Homepage, Homarr & Home Assistant |
| [REST & SSE API Reference](https://hononeko.app/miru/api/) | Interactive OpenAPI 3.1 endpoint directory, authentication, and SSE event stream docs |
| [`docs/integrating.md`](docs/integrating.md) | Developer integration guide for native `/api/v1` (SSE, webhooks, GUID lookup, recipes, Tautulli cheat sheet) |
| [`docs/environment-variables.md`](docs/environment-variables.md) | Every environment variable with defaults and validation rules |
| [`docs/docker-compose.yml`](docs/docker-compose.yml) | Annotated Docker Compose template (SQLite, PostgreSQL, OIDC) |
| [`charts/miru/README.md`](charts/miru/README.md) | Official Kubernetes Helm chart (`restricted` PSS, `HTTPRoute`, metrics) |
| [`docs/backups.md`](docs/backups.md) | Zero-downtime SQLite hot backups (`VACUUM INTO`), retention, S3 off-site uploads & encryption |
| [`docs/tautulli-api.md`](docs/tautulli-api.md) | Client setup for Kometa, Seerr, Maintainerr, Homepage, Homarr & Home Assistant |
| [`docs/webhooks.md`](docs/webhooks.md) | Outbound webhook events, JSON payloads, and HMAC-SHA256 verification |
| [`docs/history-filtering.md`](docs/history-filtering.md) | Multi-select facet pills, `key:value` shorthand, and `/api/v1/history` query params |
| [`docs/compatibility.md`](docs/compatibility.md) | SemVer stability guarantees for `/api/v1`, SSE, webhooks, and config |
| [`docs/security.md`](docs/security.md) | Full source-verified security architecture and threat model |
| [`docs/benchmarks.md`](docs/benchmarks.md) | Reproducible 10k / 100k / 1M performance benchmarks and methodology |
| [`docs/upgrading/2.0.md`](docs/upgrading/2.0.md) | Migration guide from Miru 1.x to 2.0+ |
| [`docs/grafana/miru-dashboard.json`](docs/grafana/miru-dashboard.json) | Bundled Grafana dashboard for Prometheus `GET /metrics` (`METRICS_ENABLED=true`, port `9090`) |

System endpoints: `GET /healthz` · `GET /readyz` · `GET /metrics` (opt-in) · `GET /api/v1/openapi.yaml`.

## Development

```sh
git config core.hooksPath .githooks   # enforce Conventional Commits
cp .env.example .env                  # configure local environment
./gradlew check && ./gradlew run      # backend checks & server on :8080
```

Frontend PWA ([`web/`](web/)):

```sh
cd web && bun install
bun run api:gen                       # regenerate TS types from OpenAPI spec
bun run dev                           # Vite dev server on :5173 (proxies to :8080)
bun run check && bun run test && bun run build
```
