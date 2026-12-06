# Miru (見る)

Lightweight, security-hardened media server telemetry, live stream monitor, playback history tracker, and library analytics engine for Plex and Jellyfin.

Built with **Kotlin 2.4 / JDK 25**, **Ktor 3**, **Arrow-kt**, and dual **SQLite / PostgreSQL** persistence — bundling a decoupled SvelteKit 3 + Svelte 5 PWA and OpenAPI 3.1 API into a **76.9 MiB** shell-less Distroless container.

## Screenshots

### Desktop — Live Activity

![Miru desktop dashboard showing a live Jellyfin 4K stream starting alongside active Plex streams, with animated bandwidth, stream delivery breakdown, active session cards, and recently watched plays](docs/screenshots/dashboard_web.webp)

### Mobile PWA — Dark & Light Themes

<p align="center">
  <img src="docs/screenshots/dashboard_mobile_dark.png" alt="Miru mobile PWA dark theme showing Live Activity summary cards and active Plex and Jellyfin streams" width="280" />
  <img src="docs/screenshots/dashboard_mobile_light.png" alt="Miru mobile PWA light theme showing Live Activity summary cards and active Plex and Jellyfin streams" width="280" />
</p>

## Performance

Benchmarked side-by-side against **Tautulli v2.19.1** and **Tracearr v3.3.0** (TimescaleDB + Redis) on a shared **10,000-play / 10-user** dataset (`2 vCPU / 512 MiB` app containers, Mock Plex HTTP + WebSocket + SSE server):

| Metric | Miru (SQLite) | Miru (PostgreSQL 17) | Tautulli (SQLite) | Tracearr (TS + Redis) |
| :--- | :---: | :---: | :---: | :---: |
| **Stack image (`amd64`, comp. / unpacked)** | `76.9` / **`194.8 MiB`** | `188.8` / `599.2 MiB` | **`72.8`** / `296.1 MiB` | `1,444.5` / `4,927.1 MiB` |
| **Idle RAM — app / full stack (median)** | `199.3 MiB` | `184.0` / `255.1 MiB` | **`109.4 MiB`** | `243.6` / `883.3 MiB` |
| **Cold start / 10k Tautulli import** | **`1.09 s`** / **`1.41 s`** | `1.20 s` / `2.74 s` | `1.29 s` / — | `1.78 s` / `8.29 s` |
| **Live UI latency** *(start / pause / stop)* | `527` / **`516`** / `516 ms` | — | `9.5 s` *(10s poll)* | **`34 ms`** / `2.03 s` / **`31 ms`** |
| **Cold-load wire / JS** *(browser, uncached)* | **`453.5`** / **`171.7 KiB`** | — | `499.4` / `183.8 KiB` | `1,360.1` / `1,184.8 KiB` |
| **History p.1 (`c=10`, uncached)** | **`4.1 ms`** (`2,223 req/s`) | `5.0 ms` (`1,752 req/s`) | `45.4 ms` (`175 req/s`) | `23.0 ms` (`416 req/s`) |
| **History deep p.20 (`c=10`, uncached)** | **`3.6 ms`** (`2,516 req/s`) | `4.2 ms` (`1,957 req/s`) | `92.8 ms` (`97 req/s`) | `21.2 ms` (`461 req/s`) |
| **History filtered (`c=10`, uncached)** | `9.4 ms` (`1,026 req/s`) | **`7.5 ms`** (`1,219 req/s`) | `378.5 ms` (`27 req/s`) | `22.4 ms` (`430 req/s`) |
| **All-time stats (uncached `c=1` / warm `c=10`)** | **`2.2`** / **`1.2 ms`** (`7,062 req/s`) | `3.0` / `1.3 ms` (`7,120 req/s`) | `78.1` / `996.7 ms` (`10 req/s`) | `17.0` / `21.9 ms` (`434 req/s`) |
| **User stats (uncached `c=1` / warm `c=10`)** | **`4.0`** / `1.4 ms` (`5,813 req/s`) | `4.8` / **`1.3 ms`** (`6,876 req/s`) | `1.9` / `6.2 ms` (`198 req/s`) | `9.2` / `22.6 ms` (`382 req/s`) |
| **Cached artwork (`c=10`, p50)** | `0.78 ms` (`12,079 req/s`) | — | `5.31 ms` (`191 req/s`) | **`0.72 ms`** (`12,260 req/s`) |

Compared to Tautulli and Tracearr on the same 10,000-play dataset, Miru delivers **5×–26× higher concurrent uncached history throughput**, **7.8×–35.8× faster uncached all-time analytics**, and **3×–6× faster Tautulli imports**, while shipping an **18.8× smaller compressed stack image**, **3.2×–4.4× less stack RAM**, and a **3.0× lighter cold-loaded UI** than Tracearr. The main trade-offs are ~`90 MiB` more app RAM than Tautulli's Python runtime and Miru's intentional `500 ms` live-event debounce window compared to Tracearr's undebounced Socket.io start/stop pushes — see [`docs/benchmarks.md`](docs/benchmarks.md) for full methodology, uncached vs. warm breakdowns, and reproducible harness commands.

## Security

Miru isolates media server credentials, sessions, and outbound fetches behind a hardened Ktor API boundary:

- **Auth, rate limiting & RBAC:** BouncyCastle **Argon2id** (`Semaphore(4)` concurrency cap, zeroized `CharArray`, constant-time timing parity), bounded per-IP/per-account rate limiting (`429` + `Retry-After`), proxy-aware `Secure` + `HttpOnly; SameSite=Lax` HMAC-SHA256 session cookies, native **OIDC (PKCE `S256`)** with asymmetric JWS allowlists and verified-email linking, SHA-256 hashed API keys, and fail-closed per-user & library-section RBAC across history, stats, SSE, metadata, and artwork.
- **Zero credential exposure:** Stored Plex tokens, Jellyfin API keys, and outbound webhook secrets are encrypted at rest with **AES-256-GCM** (`MIRU_ENCRYPTION_KEY`); declarative `MEDIA_SERVER_<KEY>_TOKEN` values stay server-side in memory, secrets are redacted in logs/`toString()`, and errors return RFC 7807 Problem Details without stack traces.
- **Headers, SSRF & parser hardening:** Global HTTP security headers (`nosniff`, `DENY`, strict API/SPA **CSP** with startup SHA-256 script hashes), DNS public-IP validation + socket-pinned HTTPS avatar proxy (blocking private/metadata IPs & DNS rebinding), SSRF-filtered **HMAC-SHA256** outbound webhooks, XXE-disabled XML parsers, and read-only Tautulli SQLite imports (chunked/compressed up to 1 GiB by default, plus 256 MiB legacy single-request cap).
- **Distroless & supply-chain gates:** Digest-pinned shell-less **`distroless/base-nossl-debian13:nonroot`** + 14-module `jlink` JRE (`UID 10001`), read-only rootfs with `--tmpfs /tmp:noexec,nosuid,nodev`, Kubernetes `restricted` PSS + `NetworkPolicy`, blocking **Trivy** `CRITICAL,HIGH` CVE gate, CodeQL `security-extended`, SHA-pinned Actions, and **GitHub Artifact Attestations**.

See [`docs/security.md`](docs/security.md) for the complete source-verified security profile.

## Quick Deployment

Multi-arch (`amd64`, `arm64`) images are published at [`ghcr.io/hononeko/miru`](https://github.com/hononeko/miru/pkgs/container/miru) with exact (`X.Y.Z`), floating SemVer (`X`, `X.Y`), and `latest` tags (port `8080`, SQLite in `/data` or PostgreSQL via `DB_ENGINE=postgres`).

### Docker Compose

Download the version-pinned `docker-compose.yml` from the [latest GitHub Release](https://github.com/hononeko/miru/releases/latest) (or copy [`docs/docker-compose.yml`](docs/docker-compose.yml) to track compatible `2.x` releases via `:2`), generate two 32+ char secrets, and start:

```sh
curl -fsSLO https://github.com/hononeko/miru/releases/latest/download/docker-compose.yml
cat > .env <<EOF
AUTH_SESSION_SECRET=$(openssl rand -base64 48)
MIRU_ENCRYPTION_KEY=$(openssl rand -base64 48)
EOF
docker compose up -d
```

Open <http://localhost:8080>, complete first-run admin setup, and connect one or more Plex or Jellyfin servers from **Admin** (or declare them via `MEDIA_SERVER_<KEY>_TYPE`, `MEDIA_SERVER_<KEY>_URL`, and `MEDIA_SERVER_<KEY>_TOKEN`).

> [!IMPORTANT]
> **Upgrading from Miru 1.x to 2.0?** Read [`docs/upgrading/2.0.md`](docs/upgrading/2.0.md) first — Miru 2.0 removes legacy `PLEX_*`/`JELLYFIN_*` env vars, Helm `plex.*`/`jellyfin.*` values, bare `/api/v2` Tautulli routes (now `/tautulli/<slug>/api/v2`), and `/api/v1/admin/{plex,jellyfin}/status`.

### Kubernetes & Configuration

- **Kubernetes:** `helm install miru oci://ghcr.io/hononeko/charts/miru` installs the [Helm chart](charts/miru/README.md), published with every release, with `restricted` PSS defaults and optional Gateway API `HTTPRoute`, Ingress, `NetworkPolicy`, `ServiceMonitor`, and Grafana dashboard.
- **Configuration:** Every setting is documented with defaults and validation rules in [`docs/environment-variables.md`](docs/environment-variables.md).
- **Real-time media server sync:** Subscribes to Plex and Jellyfin WebSocket streams (`MEDIA_SERVERS_WEBSOCKET_ENABLED=true`) with debounced updates, jittered reconnect backoff, and a fallback reconciler (`20s` default poll), pushing live updates to browsers over SSE.
- **API & webhooks:** [`docs/compatibility.md`](docs/compatibility.md) lists what stays compatible between releases, and [`docs/webhooks.md`](docs/webhooks.md) describes the webhook payloads and signature.
- **Playback History filtering:** [`docs/history-filtering.md`](docs/history-filtering.md) documents multi-select facet pills, search-bar `key:value` shorthand, and repeated `/api/v1/history` query parameters.
- **Kometa, Seerr & Tautulli API:** Kometa, Seerr and similar tools can read from Miru instead of Tautulli, see [`docs/tautulli-api.md`](docs/tautulli-api.md).
- **Prometheus & Grafana:** Set `METRICS_ENABLED=true` to expose Prometheus metrics at `GET /metrics` (default port `9090`); see [`charts/miru/templates/servicemonitor.yaml`](charts/miru/templates/servicemonitor.yaml) and [`docs/grafana/miru-dashboard.json`](docs/grafana/miru-dashboard.json).
- **System endpoints:** `GET /healthz` (liveness), `GET /readyz` (readiness), `GET /metrics` (opt-in Prometheus metrics), `GET /api/v1/openapi.yaml` (OpenAPI 3.1 contract).

## Development

```sh
git config core.hooksPath .githooks   # enforce Conventional Commits
cp .env.example .env                  # configure local environment
./gradlew check && ./gradlew run      # backend checks & server on :8080
```

The SvelteKit 2 + Svelte 5 PWA lives in [`web/`](web/):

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
