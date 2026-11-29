# Product

<!-- impeccable:product-schema 1 -->

## Platform

web

Installable PWA (SvelteKit 2 + Svelte 5 in `web/`), served by the Ktor backend from the same container. It has to work at phone width as well as on a desktop.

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
- **Setup and admin chores:** connecting servers (Plex OAuth, Jellyfin Quick Connect), accounts, OIDC, API keys, guardrails, webhooks, and Tautulli import.
- **Deployment:** Docker Compose or Kubernetes (Helm), often behind a reverse proxy and an SSO gateway (forward-auth is supported). Many users move over from Tautulli and bring their history with the importer.

## Capabilities and Constraints

**App surfaces** (`web/src/routes`): Live (`/`), History, Users (admin), Libraries, Wrapped (Year in Review), Admin, Login, Setup. Roles are `ADMIN` and regular users; a signed-in account that is not linked to a media-server user sees an "unlinked user" state.

**Capabilities:**
- Live Activity: active streams across servers, bandwidth (LAN/WAN), stream decisions, progress, and terminating a stream.
- History: searchable, filterable and sortable plays, with resume sessions merged.
- Stats: plays per day, top watched, clients and codecs, 7d/30d viewing heatmaps, per-user Year in Review ("Wrapped" in code).
- Libraries: sections by resolution and codec, library growth, and the admin-only Stale Media cleanup report.
- Guardrails: 4K transcode, paused timeout, and per-user concurrent stream limits, each `disabled`, `warn` (dry-run) or `enforce`, with an audit log.
- Webhooks: HMAC-SHA256 signed outbound webhooks with test sends and a delivery log.
- Tautulli SQLite importer with a dry-run preview, from the UI or the CLI.

**Terminology:** "media server" or "server" for Plex and Jellyfin collectively. Stream decisions are **Direct Play**, **Direct Stream** (remux), **HW Transcode** and **SW Transcode**. Guardrail modes are dry-run **Warn** and **Enforce**.

**Constraints:**
- The UI never opens browser tabs or windows by itself. It may do the helpful part automatically (copying a Quick Connect code, for example), then offers a clear button or link.
- Media-server integrations follow each server's official API documentation over the behaviour of third-party clients such as Tautulli.
- Secrets (`PLEX_TOKEN`, `DATABASE_PASSWORD`, `AUTH_SESSION_SECRET`, `MIRU_ADMIN_PASSWORD`, encryption keys) are never shown in the UI, logged, or returned by the API.
- The web app is not covered by the semver compatibility promise; `/api/v1`, live update events, webhooks and configuration are (`docs/compatibility.md`).
- Every persistence change ships for both SQLite and PostgreSQL.

**Known drift:** the README and the landing page still describe Miru as Plex-only. That predates the decision that Plex and Jellyfin are equal peers.

## Brand Commitments

- **Name:** Miru (見る). The landing page writes it in lowercase ("miru") as part of the hononeko tool family; the app uses "Miru".
- **Hononeko family identity is binding.** Miru must stay recognisably part of the Hononeko family (hononeko.app, sshx, doppel, koshin). Visual work extends that identity rather than replacing it.
- **Landing page:** `miru.hononeko.app`, which lives in the separate `hononeko-site` repository (`public/miru/`) and uses the family's shared theme. This repository holds the app.
- **Voice (seen in existing copy, not separately confirmed):** plain and technical, precise numbers with units, and trade-offs stated openly (for example, that Tautulli uses less RAM).

## Evidence on Hand

- **Benchmarks:** `docs/benchmarks.md`, a reproducible side-by-side against Tautulli v2.19.1 on a 10,000-play dataset. Treat it as the source of truth for figures. The README, landing page and 1.0 posts quote numbers from different benchmark runs (the landing page still gives the image as 68.0 MiB, the README 73.5 MiB), so cite the doc, not the copies.
- **Security profile:** `docs/security.md`, verified against the source.
- **Screenshots:** `docs/screenshots/` (desktop and mobile, both themes; multi-server, Jellyfin Quick Connect and history captures).
- **Release copy:** `docs/discord-1.0-post.md`, `docs/reddit-1.0-post.md`.
- **API contract:** `src/main/resources/openapi/openapi.yaml`, `docs/compatibility.md`, `docs/webhooks.md`, `docs/tautulli-api.md`.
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
