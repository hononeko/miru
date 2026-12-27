# Miru Mock Media Server Suite & Live Demo Stack

This directory contains a complete, zero-external-dependency simulated homelab and read-only public demo stack for **Miru**, built with **zero demo code inside Miru's production runtime, Helm chart, or frontend bundle**:

- **5 Realistic Mock Media Servers** (`demo/mocks/`):
  - **Home Plex** (`:32400`) — Movies, TV Shows, Plex Music, real-time `/:/websockets/notifications`, sessions (4K Dolby Vision Direct Play, 4K HDR -> 1080p HW transcode with tone-mapping, Direct Stream remux), stream termination, external TMDB/TVDB/IMDB GUIDs, and generated PNG posters/backdrops.
  - **Studio Jellyfin** (`:8096`) — Movies & TV Shows, real-time `/socket` WebSocket, SW transcode with ASS subtitle burn-in, paused session, Movies-only library RBAC for `sofia`/`guest_tv`, stream termination, user avatars, and watched history.
  - **Cinema Silo** (`:8090`) — Movies & Series, ticketed `/api/v2/events/ws` (`Sec-WebSocket-Protocol: silo.events.v2`), multi-profile support, signed profile avatars, 180 full-telemetry history rows for Miru's native Silo importer, and session termination.
  - **Hi-Res Navidrome** (`:4533`) — 10 artists, 13 albums, 42 tracks with MusicBrainz IDs, native JWT + OpenSubsonic API, live `/api/events` SSE, FLAC Direct Play + Opus transcode live streams.
  - **Live TV Dispatcharr** (`:9191`) — 8 Live TV channels (1080p/4K, multi-client shared `ESPN HD`, periodic buffering pulse, channel zapping, and 1 intentionally EPG-less channel `Classic Cinema 24/7`).
- **Cohesive Multi-Year Seed Dataset** (`demo/seed/seed-demo.mjs`):
  - Multi-year playback history across Plex (Tautulli SQLite import), Cinema Silo (native full-telemetry import), Studio Jellyfin (native import), Navidrome music tracks, and Dispatcharr Live TV channels.
  - Pre-linked cross-server personas (**Elena Vance** as Admin across 4 servers, plus unclaimed cross-server profiles for Marcus, Kenji, Maya, Liam, and Sofia, and a tracking-ignored `guest_tv` profile).
  - **Cross-Server Library Bundles** (`Shared Movies`, `Shared TV Shows`), **12-month Library Growth snapshots**, **5 deliberately unwatched 4K remuxes (~267 GB)** for Stale Media Cleanup & Storage ROI, **Stream Guardrails + Audit Log**, **Outbound Webhooks + Delivery Log**, **Year in Review (Wrapped)**, and **Timely Personal Highlights**.
- **Zero-Production-Code Read-Only Demo Architecture**:
  - **Thin Derived Demo Image (`demo/Dockerfile.demo`):** Built directly `FROM ghcr.io/hononeko/miru:<tag>` (~2s build). Keeps the exact unmodified Distroless production `miru-all.jar`, JRE, and native Rust image library, layering only the patched `/opt/miru/static/index.html` (+ `.gz`/`.br`) and external `/demo-overlay.{js,css}` (using Miru's own palette CSS custom properties and preserving Miru's strict CSP and Service Worker manifest).
  - **Fail-Closed Read-Only Edge Proxy (`demo/proxy/server.mjs`):** Sits in front of internal-only Miru (`8080`). Allows only `GET`/`HEAD`/`OPTIONS` upstream, blocks all mutating/upload methods (`POST`/`PUT`/`PATCH`/`DELETE`/custom) with RFC 7807 `403` and an 8 KiB body cap before any bytes ever touch Miru, canonicalizes decoded paths (`//`, `%XX`, `.`/`..`) to block backup downloads and OIDC/OAuth/Quick Connect routes, streams SSE (`/api/v1/streams/events`) unbuffered, and serves per-visitor cookie-backed `GET`/`PUT /api/v1/auth/me/preferences` so visitors can test themes, palettes, and timezones without touching Miru.
  - **Immutable Golden Seed + Ephemeral Scratch DB:** `seed-demo.mjs --finalize-db` disables seeded webhooks, guardrails, and scheduled jobs (while preserving all historical audit/delivery rows) and compacts a WAL-free golden `miru.db` mounted `:ro` (`chmod 0444`). At runtime, Miru uses a fresh copy of the golden DB in a disposable volume/directory, reset cleanly on every restart.

---

## 1. Local Development & Demo Preview

Build the unmodified backend fat JAR and static PWA once (optional for `--dev`, required for `--demo`):

```bash
./gradlew :miru-app:shadowJar
cd web && bun run build && cd ..
```

Start the full local stack (automatically seeds `demo/.data/miru-demo.db` on first run):

```bash
# Public demo preview (read-only edge proxy on http://127.0.0.1:8080, patched banner overlay, unmodified Miru)
./demo/dev-stack.sh start --demo

# Editable local dev mode (Vite HMR on http://127.0.0.1:5173)
./demo/dev-stack.sh start --dev

# Other commands
./demo/dev-stack.sh status
./demo/dev-stack.sh logs [all|mocks|backend|proxy|web]
./demo/dev-stack.sh seed
./demo/dev-stack.sh reset --demo
./demo/dev-stack.sh stop
```

Run the proxy and overlay patcher tests:

```bash
bun test demo/proxy/server.test.mjs
```

To run only the mock media servers standalone:

```bash
bun demo/mocks/start.mjs
# Or a subset / static non-simulating mode:
bun demo/mocks/start.mjs --only=plex,jellyfin,silo --no-auto
```

---

## 2. One-Command Docker Compose Demo

```bash
# 1. Build the base Miru image (or export MIRU_IMAGE=ghcr.io/hononeko/miru:edge)
docker build -t miru:local .

# 2. Seed & finalize the golden read-only SQLite database once
docker compose -f demo/docker-compose.yml --profile seed run --rm seeder
docker compose -f demo/docker-compose.yml --profile seed stop miru-seed-backend
docker compose -f demo/docker-compose.yml --profile seed run --rm finalize-db

# 3. Start the public read-only demo stack on http://127.0.0.1:8080
#    (golden seed mounted :ro, Miru internal-only, read-only edge proxy exposed)
docker compose -f demo/docker-compose.yml up -d
```

---

## 3. Kubernetes & Helm Demo Deployment

1. Build and push the two demo images from the repository root:

   ```bash
   docker build -f demo/Dockerfile.mocks -t ghcr.io/hononeko/miru-demo-mocks:latest .
   docker push ghcr.io/hononeko/miru-demo-mocks:latest

   docker build -f demo/Dockerfile.demo \
     --build-arg MIRU_IMAGE=ghcr.io/hononeko/miru:edge \
     -t ghcr.io/hononeko/miru-demo:edge .
   docker push ghcr.io/hononeko/miru-demo:edge
   ```

2. Deploy the hardened mock-server and read-only edge-proxy pods (`restricted` PSS):

   ```bash
   kubectl create namespace miru-demo
   kubectl apply -n miru-demo -f demo/k8s-mocks.yaml
   ```

3. Deploy Miru (kept strictly internal ClusterIP) using the unmodified `charts/miru` chart:

   ```bash
   helm upgrade --install miru-demo charts/miru -n miru-demo \
     -f demo/values-demo.yaml
   ```

4. Seed the PVC once from inside the cluster (temporarily setting `session.minPlayDurationSeconds=30`, then restoring `86400`), and point your public Ingress, Gateway `HTTPRoute`, or Cloudflare Tunnel **only** at `miru-demo-proxy:8080` (never directly at `miru-demo:8080`).

---

## 4. Mock Simulator Control APIs (`/__mock/*`)

Every mock server exposes lightweight HTTP control endpoints for triggering live UI transitions during demos or QA:

| Server | Base URL | Control Endpoints |
| --- | --- | --- |
| Plex | `http://127.0.0.1:32400` | `GET /__mock/status`, `POST /__mock/sessions/start`, `POST /__mock/sessions/stop`, `POST /__mock/sessions/state`, `POST /__mock/reset` |
| Jellyfin | `http://127.0.0.1:8096` | `GET /__mock/status`, `POST /__mock/sessions/start`, `POST /__mock/sessions/stop`, `POST /__mock/sessions/state`, `POST /__mock/reset` |
| Silo | `http://127.0.0.1:8090` | `GET /__mock/status`, `POST /__mock/sessions/start`, `POST /__mock/sessions/stop`, `POST /__mock/sessions/state`, `POST /__mock/reset` |
| Navidrome | `http://127.0.0.1:4533` | `GET /__mock/status`, `POST /__mock/streams/start`, `POST /__mock/streams/stop`, `POST /__mock/streams/pause`, `POST /__mock/reset` |
| Dispatcharr | `http://127.0.0.1:9191` | `GET /__mock/status`, `POST /__mock/clients/start`, `POST /__mock/clients/stop`, `POST /__mock/clients/zap`, `POST /__mock/channels/state`, `POST /__mock/reset` |
| Health Aggregator | `http://127.0.0.1:19000` | `GET /healthz`, `GET /status` |
