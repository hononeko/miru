# Integrating with Miru (`/api/v1`)

Miru exposes a versioned, OpenAPI 3.1 REST & Server-Sent Events (SSE) API under `/api/v1` (served live at `GET /api/v1/openapi.yaml` and covered by Miru's [SemVer compatibility guarantee](compatibility.md)). It provides one unified contract across **Plex**, **Jellyfin**, **Silo**, and future capability-restricted media providers (such as Live TV servers).

Following [ADR-003](architecture/adr-003-external-integrations-and-api-edges.md), `/api/v1` is Miru's single versioned API surface. This guide focuses specifically on **Miru's external API client edge** — the consumer endpoints used by dashboards, home automation, collection builders, request trackers, bots, and custom scripts (`X-Api-Key` / `Authorization: Bearer`). Instance administration and web-UI management endpoints (auth/OIDC flows, server onboarding wizards, accounts/API keys, guardrails, webhooks, backups, and history importers) remain documented in the full [`openapi.yaml`](../miru-api/src/main/resources/openapi/openapi.yaml).

- [Native `/api/v1` vs. Tautulli Compat](#native-apiv1-vs-tautulli-compat)
- [Authentication, RBAC & Errors](#authentication-rbac--errors)
- [Discovery, Capabilities & Identifiers](#discovery-capabilities--identifiers)
- [Real-Time Streams (SSE) & Webhooks](#real-time-streams-sse--webhooks)
- [Integration Recipes](#integration-recipes)
  - [Dashboard / Live Activity Widget (Homepage, Homarr, custom HUD)](#dashboard--live-activity-widget-homepage-homarr-custom-hud)
  - [Home Automation & Presence Sensors (Home Assistant)](#home-automation--presence-sensors-home-assistant)
  - [Media Request & Watch-History Lookups (Seerr-style)](#media-request--watch-history-lookups-seerr-style)
  - [Seerr Request Hygiene & Funnel Automation (`ENABLE_SEERR_INTEGRATION=true`)](#seerr-request-hygiene--funnel-automation-enable_seerr_integrationtrue)
  - [Collection Builders & Retention Automation (Kometa / Maintainerr-style)](#collection-builders--retention-automation-kometa--maintainerr-style)
- [Tautulli → Miru `/api/v1` Cheat Sheet](#tautulli--miru-apiv1-cheat-sheet)

---

## Native `/api/v1` vs. Tautulli Compat

| Use case | Recommended API | Why |
| :--- | :--- | :--- |
| New integrations, dashboards, bots, Home Assistant, Seerr/Kometa native drivers | **Native `/api/v1`** | Unified across Plex, Jellyfin, Silo, and future providers; real-time SSE push; signed HMAC-SHA256 webhooks; canonical cross-server GUID lookup (`/media/resolve`); scoped `USER` API keys; flexible ranked stats (`/stats/top`); Storage ROI & transcode causes; strict SemVer stability. |
| Existing Tautulli-only tools without native Miru support | **Opt-in [`/tautulli/{serverRef}/api/v2`](tautulli-api.md)** | Read-only compatible subset per Plex server when `ENABLE_TAUTULLI_COMPAT_API=true`. Plex-only, `ADMIN` API keys only, polling only. |

---

## Authentication, RBAC & Errors

### API Keys

Create API keys in **Admin → API Keys** (`POST /api/v1/admin/api-keys`). Verify a key's role and linked viewer scope at any time with `GET /api/v1/auth/me`. Each key is scoped to a Miru role:

- **`ADMIN` key:** Full read/write access across all configured servers, users, libraries, history, ranked stats, and admin endpoints (`/api/v1/admin/*`, `/api/v1/streams/{sessionId}/terminate`).
- **`USER` key:** Fail-closed per-viewer and per-library-section RBAC:
  - Active streams, history, and stats are automatically restricted to the caller's linked media user profiles.
  - `GET /api/v1/media/*` and `GET /api/v1/libraries/*` hide or refuse (`403`) items in unshared library sections.
  - `GET /api/v1/media/resolve` filters resolved targets down to accessible sections only.
  - `GET /api/v1/stats/top` omits `uniqueViewers` and restricts `entity=users` to the caller's own viewer.

Send the key in either header (never in query strings on `/api/v1`):

```http
X-Api-Key: miru_...
```

or:

```http
Authorization: Bearer miru_...
```

### Error Format (RFC 7807 Problem Details)

All `/api/v1` errors return `application/problem+json` with a stable `type` URI under `https://miru.hononeko.app/errors/`:

| Status | Meaning | Client handling |
| :--- | :--- | :--- |
| `400` | Validation error (`errors` map lists invalid query/body fields) | Fix request parameters; do not retry blindly. |
| `401` | Missing, revoked, or expired API key / session | Re-authenticate or check `X-Api-Key`. |
| `403` | Insufficient role or unshared library/viewer scope | Expected for `USER`-scoped keys on restricted resources. |
| `404` | Server, user, history record, or media item not found | Treat as absent (check `removedFromServer` on media details/stats for archived history). |
| `409` | Conflict, disabled opt-in feature (e.g. `ENABLE_SEERR_INTEGRATION=false`), or unsupported server capability (e.g. `supportsMediaChildren = false` or `supportsTermination = false`) | Check `GET /api/v1/system/capabilities` and per-server `capabilities` on `GET /api/v1/servers` before calling optional features. |
| `429` | Per-IP / per-account rate limit exceeded | Respect the `Retry-After` response header before retrying. |
| `502` | Upstream media server returned an error | Back off and retry; upstream credentials/URLs are never leaked. |
| `503` | Standby replica in HA leader-election mode (`leaderOnly`) or database/service unavailable | Retry against the active leader or honor `Retry-After`. |

---

## Discovery, Capabilities & Identifiers

### 1. Discover Enabled Instance Features

Before calling feature-gated endpoints (such as Seerr request analytics), probe `GET /api/v1/system/capabilities` (`Cache-Control: no-store`):

```sh
curl -sS -H "X-Api-Key: $MIRU_API_KEY" "$MIRU_URL/api/v1/system/capabilities"
# { "features": { "seerrIntegration": true, "tautulliCompatApi": false, "music": false, "liveTv": false, "notifications": true, "mediaRequests": true, "reportedIssues": true, "mediaRequestTriage": true } }
```

When a feature flag is disabled (`false`), gated endpoints (including probing or connecting feature-gated music/Live TV providers) fail closed with RFC 7807 `409 Conflict` (`https://miru.hononeko.app/errors/conflict`) after auth/RBAC checks.

### 2. Discover Servers & Server Capabilities

Call `GET /api/v1/servers` (or `GET /api/v1/admin/servers` for admin-only `availableProviders`, `authMethod`, `authUsername`, `version`, `platform`, `pollIntervalSeconds`, and `dataSummary`):

```sh
curl -sS -H "X-Api-Key: $MIRU_API_KEY" "$MIRU_URL/api/v1/servers"
```

Every server entry exposes:
- **`id`**: Immutable UUID.
- **`slug`**: Persistent, URL-safe identifier (e.g. `plex-main`, `jellyfin-living`). **Every `/api/v1` endpoint accepting `?serverId=` (including SSE `/api/v1/streams/events`) accepts either `id` or `slug`.**
- **`capabilities`**: Adapt UI and API calls to capability flags instead of switching on `serverType`:
  - `supportsLibraries` — browseable library sections & items
  - `supportsLibraryAccess` — per-user library-section grants (`sharedLibraries`)
  - `supportsUserRoster` — syncable user list
  - `supportsTermination` — remote stream termination
  - `supportsRealtime` — push WebSocket vs. polling
  - `supportsDeepLinks` — external item deep links
  - `supportsMediaChildren` — live upstream `GET /api/v1/media/{ratingKey}/children` (servers with `supportsMediaChildren = false` and `supportsLibraries = true`, such as Silo, still serve complete synced episodes/tracks for shows/artists via `?allLeaves=true` once a deep library sync has completed)
  - `supportsMediaDetails` — server supports live item metadata lookups (`GET /api/v1/media/{ratingKey}`)
  - `supportsPlaybackProgress` — streams report bounded duration and scrubbable playback offset (true for VOD/DVR/EPG-backed streams including Dispatcharr VOD & catch-up EPG; live channels without EPG omit duration)
  - `supportsUserIdentity` — streams map to real user accounts rather than synthetic client labels (Dispatcharr supports hybrid identity: authenticated `user_id` streams map to synced Dispatcharr users, while anonymous IPTV client streams without a `user_id` fall back to `client:*` labels visible to `ADMIN` accounts only and exempt from concurrent-stream guardrails and `user.new_device` webhooks)
  - `supportedMediaTypes` — subset of `movie`, `episode`, `season`, `show`, `artist`, `album`, `track`, `clip`, `live_tv` (`live_tv` is advertised only when `ENABLE_LIVE_TV=true`)

> [!NOTE]
> **Live TV & Dispatcharr (`ENABLE_LIVE_TV=true`):**
> - Enabling `ENABLE_LIVE_TV=true` activates Live TV session tracking across Plex/Jellyfin DVR tuners and dedicated Live TV providers (**Dispatcharr**), surfaces channel rankings in `GET /api/v1/stats/overview` (`topChannels`) and `GET /api/v1/stats/top?entity=channels`, and records `live_tv` plays with `completionPercent = 0.0` (excluded from `averageCompletionPercent` denominators so Live TV never skews VOD completion metrics).
> - **Dispatcharr notes:** Connects via Personal API Key (`X-API-Key`, auto-revoked on disconnect) or Username/Password (JWT with automatic refresh and real-time `/ws/` WebSocket updates). Uses combined live, VOD, and catch-up stats (`/proxy/stats/`, falling back automatically to `/proxy/ts/status` on older Dispatcharr builds) with user roster sync, live/VOD/catch-up stream termination, catch-up EPG & VOD poster caching, and hybrid identity (`user_id` attribution for authenticated streams; `client:*` admin-only fallback for anonymous IPTV clients).

### 3. Resolve Media Across Servers by Canonical External GUID

Never scrape titles to map TMDB/TVDB/IMDb/MusicBrainz IDs to server-local `ratingKey`s. Use `GET /api/v1/media/resolve`:

```sh
curl -sS -H "X-Api-Key: $MIRU_API_KEY" \
  "$MIRU_URL/api/v1/media/resolve?guid=tmdb://603&mediaType=movie"
```

- Accepts canonical (`tmdb://603`, `tvdb://81189`, `imdb://tt0133093`, `mbid://...`) or shorthand (`tmdb:603`, `imdb:tt0133093`) GUIDs.
- Pass `mediaType` (`movie`, `show`, `episode`, `artist`, `album`, `track`) to disambiguate colliding numeric IDs (e.g. TMDB movie vs. show with the same numeric ID).
- Optionally narrow to one server via `serverId=<slug-or-uuid>`.
- Returns canonical matches with every server `target` (`serverId`, `serverSlug`, `ratingKey`, `sectionKey`, `available`, `thumbUrl`, `externalUrl`).

### 4. Users, Libraries, Bundles & Proxied Artwork

- **Users:** `GET /api/v1/users` merges linked cross-server profiles by default (`merged=true`), returning canonical `accountId` + `linkedProfiles[]` (each with `externalUserId` and `sharedLibraries`). Filter by upstream user ID via `?externalUserId=<id>` (and optionally `serverId=<slug>`), or filter history directly via `GET /api/v1/history?serverId=<slug>&externalUserId=<id>`.
- **Libraries & Bundles:** `GET /api/v1/libraries?includeStats=true` returns accessible sections and active bundles with optional `totalPlays`, `totalWatchDurationSec`, `lastPlayedAtMs`, and `lastPlayedTitle`. Pass `?bundled=true|false` on `/libraries/recent`, `/libraries/hygiene`, and `/libraries/storage-roi` to toggle cross-server deduplication, or query a specific bundle via `/api/v1/libraries/bundles/{id}` (`/recent`, `/storage-roi`, `/stale`). Treat `id` as opaque for `/api/v1/libraries/{id}/*` path segments; use `sectionKey` for `?libraryId=` query filters on `/api/v1/history` and `/api/v1/stats/top`.
- **Proxied artwork:** Use `thumbUrl`, `artUrl`, and `avatarUrl` returned by Miru directly (e.g. `/api/v1/media/{ratingKey}/thumb?serverId=...&w=320`). Miru proxies, caches, and resizes images without exposing upstream media server tokens.

---

## Real-Time Streams (SSE) & Webhooks

### Server-Sent Events (`GET /api/v1/streams/events`)

Prefer SSE over polling for live dashboards and home automation. Connect with `Accept: text/event-stream` and `X-Api-Key` (optionally scoped by `?serverId=<slug>`):

| Event | Payload | Purpose |
| :--- | :--- | :--- |
| `snapshot` | `ActiveStreamsResponse` (`streams`, `totalCount`, `summary`) | Sent immediately on connect; replaces local state. |
| `session_started` | `ActiveStreamDto` | A playback session started. |
| `session_updated` | `ActiveStreamDto` | Progress, state (`playing`/`paused`/`buffering`), or transcode telemetry changed. |
| `session_stopped` | `{ "sessionKey": "...", "serverId": "..." }` | A playback session ended. |
| `server_status` | `MediaServersResponse` | Server health, reachability, or WebSocket state changed. |
| `user_notification` | `UserNotificationEventDto` | Per-account in-app/push notification event (supports `Last-Event-ID` / `afterNotificationId` replay when `ENABLE_NOTIFICATIONS=true`). |
| `heartbeat` | `HeartbeatEventDto` | Emitted every 15 seconds so clients detect stalled connections. |

**Reverse proxy note:** Disable response buffering on `/api/v1/streams/events` (`proxy_buffering off;` in Nginx, `flush_interval -1` in Caddy) and reconnect with exponential backoff if no `heartbeat` arrives within ~35 seconds.

### Outbound Webhooks (HMAC-SHA256)

For serverless or event-driven automations, configure outbound webhooks in **Admin → Webhooks** (see [`docs/webhooks.md`](webhooks.md) for all 30+ event types and JSON schemas). Every signed delivery includes `X-Miru-Signature-256: sha256=<hex>` computed over the raw UTF-8 request body:

```ts
import { createHmac, timingSafeEqual } from 'node:crypto';

export function verifyMiruSignature(rawBody: Buffer, header: string, secret: string): boolean {
  const expected = `sha256=${createHmac('sha256', secret).update(rawBody).digest('hex')}`;
  const a = Buffer.from(header);
  const b = Buffer.from(expected);
  return a.length === b.length && timingSafeEqual(a, b);
}
```

---

## Integration Recipes

### Dashboard / Live Activity Widget (Homepage, Homarr, custom HUD)

Fetch active sessions plus pre-aggregated transcode & LAN/WAN bandwidth counters in **one call**:

```sh
curl -sS -H "X-Api-Key: $MIRU_API_KEY" \
  "$MIRU_URL/api/v1/streams" | jq '{
    streams: .summary.totalStreams,
    directPlay: .summary.directPlay,
    directStream: .summary.directStream,
    transcode: .summary.transcode,
    hwTranscode: .summary.hwTranscode,
    totalKbps: .summary.totalBandwidthKbps,
    lanKbps: .summary.lanBandwidthKbps,
    wanKbps: .summary.wanBandwidthKbps
  }'
```

Narrow to a single server with `?serverId=plex-main` or a single session with `?sessionKey=...` / `?sessionId=...`.

### Home Automation & Presence Sensors (Home Assistant)

Stream real-time state updates over SSE without polling:

```python
import json
import urllib.request

req = urllib.request.Request(
    f"{MIRU_URL}/api/v1/streams/events",
    headers={"X-Api-Key": MIRU_API_KEY, "Accept": "text/event-stream"},
)
with urllib.request.urlopen(req, timeout=60) as resp:
    event = None
    for raw in resp:
        line = raw.decode("utf-8").rstrip("\r\n")
        if line.startswith("event:"):
            event = line.split(":", 1)[1].strip()
        elif line.startswith("data:") and event in {"snapshot", "session_started", "session_updated", "session_stopped"}:
            payload = json.loads(line.split(":", 1)[1].strip())
            print(event, payload)
```

For quick library totals and play counts in a Home Assistant REST sensor:

```sh
curl -sS -H "X-Api-Key: $MIRU_API_KEY" \
  "$MIRU_URL/api/v1/libraries?includeStats=true"
```

### Media Request & Watch-History Lookups (Seerr-style)

1. Resolve a TMDB/TVDB/IMDb ID to Miru server targets:

```sh
curl -sS -H "X-Api-Key: $MIRU_API_KEY" \
  "$MIRU_URL/api/v1/media/resolve?guid=tmdb://603&mediaType=movie"
```

2. Fetch rolling `1d` / `7d` / `30d` / `all` (`0`) watch counts and per-user breakdown for a target `(serverId, ratingKey)`:

```sh
curl -sS -H "X-Api-Key: $MIRU_API_KEY" \
  "$MIRU_URL/api/v1/media/12345/stats?serverId=plex-main&days=1,7,30,0"
```

3. Fetch a specific upstream user's `1d` or `30d` stats and recent watch history using their upstream `externalUserId`:

```sh
# Look up Miru user by upstream ID
curl -sS -H "X-Api-Key: $MIRU_API_KEY" \
  "$MIRU_URL/api/v1/users?serverId=plex-main&externalUserId=1001"

# Fetch their 1d watch summary
curl -sS -H "X-Api-Key: $MIRU_API_KEY" \
  "$MIRU_URL/api/v1/users/<miruUserId>/stats?range=1d"

# Fetch their recent playback history directly by externalUserId
curl -sS -H "X-Api-Key: $MIRU_API_KEY" \
  "$MIRU_URL/api/v1/history?serverId=plex-main&externalUserId=1001&pageSize=20"
```

### Media Request Hygiene & Funnel Automation (`ENABLE_MEDIA_REQUESTS=true`)

When Media Requests are enabled (confirm `features.mediaRequests === true` on `GET /api/v1/system/capabilities`) and at least one request source (**Silo** and/or opt-in **Seerr** via `ENABLE_SEERR_INTEGRATION=true`) is configured, automation scripts and dashboards can query unwatched requested media ("zombie requests"), overall conversion funnels, requester watch rates, and per-user follow-through:

```sh
# 1. List unwatched Seerr-requested items older than 60 days, largest first (ADMIN key)
curl -sS -H "X-Api-Key: $MIRU_ADMIN_API_KEY" \
  "$MIRU_URL/api/v1/libraries/zombie-requests?unwatchedDays=60&scope=anyone&sort=size_desc&limit=50"

# 2. Fetch 90-day Request-to-Play funnel stages and time-to-first-play distribution (ADMIN key)
curl -sS -H "X-Api-Key: $MIRU_ADMIN_API_KEY" \
  "$MIRU_URL/api/v1/stats/request-funnel?range=90d"

# 3. Fetch the authenticated viewer's personal request follow-through and waiting-to-watch list (USER or ADMIN key)
curl -sS -H "X-Api-Key: $MIRU_API_KEY" \
  "$MIRU_URL/api/v1/stats/request-funnel/me?range=90d"
```

Item details (`GET /api/v1/media/{ratingKey}?serverId=...`) also include an optional `seerr` object with browser deep-links (`seerrUrl`, subject to admin viewer-visibility settings) and RBAC-scoped requester provenance when matched to a synced Seerr request.

### Collection Builders & Retention Automation (Kometa / Maintainerr-style)

Rank top movies, shows, artists, or users with bounded SQL pagination (up to `limit=10000`):

```sh
# Top 50 most popular movies in the last 30 days (by distinct viewers)
curl -sS -H "X-Api-Key: $MIRU_API_KEY" \
  "$MIRU_URL/api/v1/stats/top?entity=movies&sortBy=uniqueViewers&days=30&serverId=plex-main&libraryId=1&limit=50"

# Most watched shows in a custom ISO-8601 window (by total duration)
curl -sS -H "X-Api-Key: $MIRU_API_KEY" \
  "$MIRU_URL/api/v1/stats/top?entity=shows&sortBy=duration&from=2026-01-01T00:00:00Z&to=2026-03-31T23:59:59Z&limit=25"
```

Inspect container hierarchies and filter play history by show, season, or item for retention rules:

```sh
# List seasons of a show (or pass allLeaves=true for all episodes; also supported for deep-synced Silo shows)
curl -sS -H "X-Api-Key: $MIRU_API_KEY" \
  "$MIRU_URL/api/v1/media/54000/children?serverId=plex-main"

# Query all plays for a show (grandparentRatingKey) or a single season (parentRatingKey)
curl -sS -H "X-Api-Key: $MIRU_API_KEY" \
  "$MIRU_URL/api/v1/history?serverId=plex-main&grandparentRatingKey=54000&pageSize=100"

curl -sS -H "X-Api-Key: $MIRU_API_KEY" \
  "$MIRU_URL/api/v1/history?serverId=plex-main&parentRatingKey=54300&pageSize=100"
```

---

## Tautulli → Miru `/api/v1` Cheat Sheet

| Tautulli `cmd` | Miru native `/api/v1` equivalent |
| :--- | :--- |
| `get_activity` | `GET /api/v1/streams` (or push SSE `GET /api/v1/streams/events`) |
| `get_activity` (`session_key` / `session_id`) | `GET /api/v1/streams?sessionKey=...` / `?sessionId=...` |
| `terminate_session` | `POST /api/v1/streams/{sessionId}/terminate` |
| `get_history` (`rating_key`, `parent_rating_key`, `grandparent_rating_key`, `user_id`) | `GET /api/v1/history?ratingKey=...&parentRatingKey=...&grandparentRatingKey=...&externalUserId=...&serverId=...` |
| `get_home_stats` (`top_movies`, `top_tv`, `top_music`, `top_users`, `popular_*`) | `GET /api/v1/stats/top?entity=movies\|shows\|artists\|users&sortBy=plays\|duration\|uniqueViewers` |
| `get_libraries` / `get_libraries_table` | `GET /api/v1/libraries?includeStats=true` |
| `get_library` / `get_library_watch_time_stats` | `GET /api/v1/libraries/{id}` & `GET /api/v1/libraries/{id}/stats` |
| `get_recently_added` | `GET /api/v1/libraries/recent` or `GET /api/v1/libraries/{id}/recent` |
| `get_metadata` | `GET /api/v1/media/{ratingKey}?serverId=...` |
| `get_children_metadata` | `GET /api/v1/media/{ratingKey}/children?serverId=...&allLeaves=false\|true` |
| `get_item_watch_time_stats` + `get_item_user_stats` | `GET /api/v1/media/{ratingKey}/stats?serverId=...&days=1,7,30,0` |
| *(new in Miru)* External TMDB/TVDB/IMDb/MBID lookup | `GET /api/v1/media/resolve?guid=tmdb://...` |
| `get_users` / `get_user` | `GET /api/v1/users?externalUserId=...` & `GET /api/v1/users/{id}` |
| `get_user_watch_time_stats` (`1d`/`7d`/`30d`/`all`) | `GET /api/v1/users/{id}/stats?range=1d\|7d\|30d\|90d\|365d\|all` |
| `get_server_info` / `get_tautulli_info` | `GET /api/v1/servers`, `GET /api/v1/admin/servers`, `GET /healthz`, `GET /api/v1/system/capabilities` |
| `pms_image_proxy` | `GET /api/v1/media/{ratingKey}/thumb` & `GET /api/v1/media/{ratingKey}/art` |

---

## Inbound Webhooks (Push Nudges)

External services and connected media servers can push lightweight authenticated wakeups to `POST /api/v1/webhooks/inbound/{endpointId}` to trigger targeted `media_requests`, `reported_issues`, `library_catalog`, or `live_sessions` syncs immediately (see [Webhooks Guide](webhooks.md#inbound-webhooks-push-nudges-into-miru)).

- **Seerr Instant Sync Webhook (`ENABLE_SEERR_INTEGRATION=true`):** Supports one-click auto-configuration from **Admin → Integrations → Seerr** (or `POST /api/v1/admin/integrations/seerr/inbound-webhook/auto-configure`) using the built-in `seerr` classifier and `bearer_token` auth (no `MIRU_ENCRYPTION_KEY` required, works over both `http://` and `https://` for UI-managed and env-managed Seerr, with topics intersecting `ENABLE_MEDIA_REQUESTS` / `ENABLE_REPORTED_ISSUES`). Refuses to overwrite an active non-Miru Seerr webhook unless `overwriteExisting: true` is confirmed.
- **Silo Instant Sync Webhook:** Supports one-click auto-configuration from **Admin → Integrations → Silo** (or `POST /api/v1/admin/integrations/servers/silo/{serverId}/inbound-webhook/auto-configure`), which registers a generic Server Notification Channel on Silo for instant media request syncs over `https://` (`hmacScheme = silo_v1`, `X-Silo-Signature`). For private/LAN Miru addresses, enable **Allow webhooks to private addresses** in Silo under **Settings → Notifications → Personal webhooks → Advanced**.
- **Silo Companion Plugin ([`silo-plugin-miru`](https://github.com/hononeko/silo-plugin-miru)):** Optional Silo plugin (`hononeko.miru`) with one-click pairing from **Admin → Integrations → Silo → Miru Companion Plugin**. Enables instant reported issues, bidirectional Resolve/Dismiss/Reopen, admin replies and internal notes, and LAN/HTTP-friendly catalog & live-session push (`miru_v1` HMAC or `bearer_token`).
