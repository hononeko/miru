# Product

<!-- impeccable:product-schema 1 -->

## Platform

web

Installable PWA (SvelteKit 3 + Svelte 5 in `web/`), served by the Ktor backend from the same container. It has to work at phone width as well as on a desktop.

## Users

- **Primary: the server admin.** The person who runs one or more self-hosted media servers (Plex, Jellyfin) for a household, family or friends, usually in a homelab. They deploy Miru, connect the servers and accounts, and are responsible when playback goes wrong.
- **Secondary: viewers.** Family and friends who sign in with a scoped account linked to their media-server user. They see only their own history, stats and Year in Review, limited to the libraries shared with them. Their needs never outrank the admin's, and their scoping is never relaxed for convenience.
- **Machine consumers.** Kometa, Seerr and other tools that read the Tautulli-compatible `/api/v2`, scripts using API keys against `/api/v1`, webhook receivers, and Prometheus/Grafana.

## Product Purpose

Miru (見る, "to see / to watch") shows what is happening on your media servers right now and what has happened over time: live streams and how each one is delivered, playback history, viewing patterns, and library health. It replaces Tautulli for people who want live updates, more than one media server, real multi-user isolation, and something that fits a modern self-hosted or Kubernetes setup.

Success means the admin can answer "what's playing and why is it buffering?" within seconds from a phone, can leave a tab open as a live dashboard they trust, and can hand a viewer an account without worrying about what that viewer can see.

## Positioning

All four claims hold together; future work should not trade one away for another:

1. **Real-time, no polling.** Plex and Jellyfin events are pushed to the browser over SSE in about half a second, with a fallback reconciler if the server socket drops.
2. **One monitor, many servers.** Plex and Jellyfin are equal peers, shown side by side in one view. Language and design stay media-server-neutral, and more server types may follow.
3. **Hardened and scoped.** Local accounts, OIDC single sign-on and API keys; viewers are scoped to their own data and shared libraries, and scoping fails closed. Media-server tokens and webhook secrets are encrypted at rest and never reach the browser. The API and SPA run under a strict CSP, and deployments target Kubernetes `restricted` Pod Security Standards.
4. **Small and ops-native.** A single Distroless image (`amd64`, `arm64`), SQLite out of the box or PostgreSQL by setting, a Helm chart, health and readiness probes, opt-in Prometheus metrics, and a versioned API with a written compatibility promise.

## Operating Context

- **Quick phone check:** something buffers or someone asks whether the server is down; the admin opens the PWA on a phone to see live streams, transcodes and bandwidth.
- **Always-on desktop tab:** Live Activity left open on a desk monitor while the admin does other things. It must stay correct and calm for hours without a reload.
- **Periodic review:** reading history, stats, heatmaps, library growth and the stale-media report.
- **Setup and admin chores:** connecting servers (Plex OAuth, Jellyfin Quick Connect, or API credentials), accounts and user linking, OIDC, API keys, guardrails, webhooks, and Tautulli import.
- **Deployment:** Docker Compose or Kubernetes (Helm), often behind a reverse proxy and an SSO gateway (native OIDC, or `AUTH_MODE=none` behind forward-auth with network isolation). Many users move over from Tautulli and bring their history with the importer.

## Capabilities and Constraints

**App surfaces** (`web/src/routes`): Live (`/`), History (`/history`), Users and per-user detail (`/users`, `/users/[id]`, admin), Libraries and section detail (`/libraries`, `/libraries/[key]`), Wrapped (`/wrapped`, viewer Year in Review; admins also view any user's Year in Review on `/users/[id]`), Admin (`/admin`), Login (`/login`), Setup (`/setup`). Roles are `ADMIN` and `USER`; a signed-in `USER` account that is not linked to a media-server user sees an "unlinked user" state.

**Capabilities:**
- Live Activity: active streams across servers, bandwidth (LAN/WAN), stream decisions, progress, terminating a stream, and explicit browser-connection and per-server staleness/offline status.
- History: searchable, filterable (multi-select pills and `key:value` search shorthand across user, media type, stream decision, transcode cause, player and platform, plus server and date range) and sortable plays, with resume sessions merged.
- Users & accounts: synced per-server user rosters (Plex and Jellyfin), Miru-specific unified display names (aliases), manual or verified-email cross-server account linking, and deactivated-user handling that preserves historical plays while marking former users.
- Stats: plays per day, top watched, clients and codecs, 7d/30d viewing heatmaps with per-hour play drill-down into History, and per-user Year in Review ("Wrapped" in code).
- Libraries: sections by resolution and codec, library growth, and the admin-only Stale Media cleanup report.
- Guardrails: 4K transcode, paused timeout, and per-user concurrent stream limits, each `disabled`, `warn` (dry-run) or `enforce`, with an audit log.
- Webhooks: HMAC-SHA256 signed outbound webhooks with test sends and a delivery log.
- Tautulli SQLite importer with a dry-run preview, from the UI or the CLI.

**Terminology:** "media server" or "server" for Plex and Jellyfin collectively. Stream decisions are **Direct Play**, **Direct Stream** (remux), **HW Transcode** and **SW Transcode**. Guardrail modes are dry-run **Warn** and **Enforce**. Browser live connection states are **Live**, **Connecting**, **Reconnecting** and **Offline**; per-server states are **Live**, **Polling**, **Reconnecting**, **Offline** and **Unknown**.

**Constraints:**
- The UI never opens browser tabs or windows by itself. It may do the helpful part automatically (copying a Quick Connect code, for example), then offers a clear button or link.
- Media-server integrations follow each server's official API documentation over the behaviour of third-party clients such as Tautulli.
- Secrets (`PLEX_TOKEN`, `JELLYFIN_API_KEY`, `DATABASE_PASSWORD`, `AUTH_SESSION_SECRET`, `MIRU_ADMIN_PASSWORD`, `MIRU_ENCRYPTION_KEY`, `OIDC_CLIENT_SECRET`, plus saved server tokens and webhook secrets) are never shown in the UI, logged, or returned by the API.
- The web app and `/api/v2` are not covered by the semver compatibility promise; `/api/v1`, live update events, webhooks and configuration are (`docs/compatibility.md`).
- Every persistence change ships migrations and passing tests for both SQLite and PostgreSQL.

**Known drift:** `README.md`, the landing page (`miru.hononeko.app`), and older notes in `docs/environment-variables.md`, `docs/security.md` and `AGENTS.md` still describe parts of Miru as Plex-only (and `README.md` still cites SvelteKit 2). That predates Plex and Jellyfin being equal peers and the SvelteKit 3 upgrade.

## Brand Commitments

- **Name:** Miru (見る). The landing page writes it in lowercase ("miru") as part of the hononeko tool family; the app uses "Miru".
- **Hononeko family identity is binding.** Miru must stay recognisably part of the Hononeko family (hononeko.app, sshx, doppel, koshin). Visual work extends that identity rather than replacing it.
- **Landing page:** `miru.hononeko.app`, which lives in the separate `hononeko-site` repository (`public/miru/`) and uses the family's shared theme. This repository holds the app.
- **Voice:** plain and technical, precise numbers with units, and trade-offs stated openly (for example, that Tautulli uses less RAM).

## Evidence on Hand

- **Benchmarks:** `docs/benchmarks.md`, a reproducible side-by-side against Tautulli v2.19.1 on a 10,000-play dataset (`2026-11-28`, `d3a940a`). Treat it as the source of truth for figures; downstream copies such as the external landing page can lag behind (for example, quoting an older 68.0 MiB image size against the current 73.5 MiB), so cite `docs/benchmarks.md`, not copies.
- **Security profile:** `docs/security.md`, verified against the source.
- **Screenshots:** `docs/screenshots/` (`dashboard_web.webp`, `dashboard_mobile_dark.png`, `dashboard_mobile_light.png`, `history_analytics_web.png`, `history_web.png`, `admin_web.png`, `libraries_stale_web.png`, `wrapped_web.png` — desktop and mobile, both themes).
- **API and configuration contracts:** `src/main/resources/openapi/openapi.yaml`, `docs/compatibility.md`, `docs/history-filtering.md`, `docs/webhooks.md`, `docs/tautulli-api.md`, `docs/environment-variables.md`.
- **Absent, do not fabricate:** user counts, install numbers, testimonials, named adopters, press coverage, and Emby or other server support.

## Product Principles

1. **The admin's job comes first, and viewers' privacy is never the price.** Admin workflows set priorities. Viewer scoping fails closed and is never loosened to make an admin screen simpler.
2. **Live means live, and honest about it.** What the UI shows comes from pushed events, and the UI says plainly when the connection or a server is down instead of showing stale data as current.
3. **Servers are peers.** No media server is the default or the reference. In multi-server views every stream, play and library shows which server it came from.
4. **Ten seconds on a phone, hours on a desk.** Every core surface works for a quick phone glance and as an always-on desktop dashboard.
5. **Security and candour are features.** Secrets stay server-side, claims come from measured evidence, and trade-offs are stated rather than hidden.

## Accessibility & Inclusion

- **WCAG 2.2 AA is a hard requirement** in both light and dark themes and at phone width. That covers contrast (including the 3:1 non-text contrast for controls), visible focus that is not obscured, minimum target size, full keyboard operation, and respecting reduced motion.
- Status and chart series never rely on colour alone. Stream decisions and series identity always carry a text label or another cue as well.
- Playwright end-to-end suites cover desktop, tablet and mobile (`web/e2e/`).
