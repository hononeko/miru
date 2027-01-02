# Environment variables

Miru is configured entirely through environment variables. All of them are optional except where marked **required**; secrets are marked 🔒 and are never logged or returned by the API.

Miru validates every setting on startup. If any are invalid, it logs each problem with the variable's name and exits with status 1, so a bad configuration fails at once instead of at first use.

A variable that is empty or contains only whitespace counts as unset. Apart from the logging and container image variables, each setting can also be given by its key in [`application.conf`](../miru-app/src/main/resources/application.conf), for example `miru.server.port`; the environment variable takes precedence.

For examples, see [`docker-compose.yml`](docker-compose.yml), the [Helm chart](../charts/miru/README.md) and [`.env.example`](../.env.example) for local development.

## Server

| Variable | Default | Description |
| --- | --- | --- |
| `MIRU_HOST` | `0.0.0.0` | Address the HTTP server binds to. |
| `MIRU_PORT` | `8080` | Port the HTTP server listens on, from 1 to 65535. Falls back to `PORT` when unset. |
| `MIRU_CORS_ALLOWED_ORIGINS` | *(none)* | Comma-separated origins allowed to call the API from another origin with credentials, for example `http://localhost:5173` for the Vite dev server. Every entry must include an explicit `http://` or `https://` scheme and valid host (optional port), with no wildcards (`*`), userinfo, path, trailing slash, query, or fragment; invalid entries fail startup validation. Leave unset when the web UI is served by Miru itself. |
| `MIRU_TRUST_PROXY_HEADERS` | `false` | Set `true` only behind a single trusted reverse proxy. When enabled, Miru honors the rightmost entry in `X-Forwarded-For` (falling back to `X-Real-IP`) for authentication rate limiting. Leave `false` when Miru is exposed directly so clients cannot spoof forwarding headers. |
| `MIRU_MAX_HEADER_SIZE_BYTES` | `32768` | Maximum total size, in bytes, of incoming HTTP request headers accepted by the Netty server (`8192` to `65536`). Raised above Netty's 8 KiB default so requests carrying large `Cookie` or proxy headers (for example behind Envoy Gateway, Authelia, Authentik, or OIDC proxies with shared parent-domain cookies) are not rejected with `400 Bad Request` / `431 Request Header Fields Too Large`. |
| `STATIC_WEB_DIR` | *(none)*; `/opt/miru/static` in the container image | Directory of the built web UI (`web/build`) to serve, with SPA fallback to `index.html`. When unset, Miru serves only the API. |
| `MIRU_VERSION` | JAR manifest `Implementation-Version`, else `dev` | Fallback application version reported by `GET /healthz`, release update checks, `X-Plex-Version` during Plex OAuth, and version telemetry when running outside the official container image. Ignored when `MIRU_BUILD_VERSION` (baked into the container image) or `-Dmiru.version` is set, so using `MIRU_VERSION` in a Compose `.env` for image tags cannot override the running image's version. |
| `UPDATE_CHECK_ENABLED` | `true` | Checks GitHub Releases for newer Miru versions and surfaces available updates in Admin System Status. Set to `false` for offline environments. |
| `TELEMETRY_ENABLED` | `true` | Enables the daily anonymous version heartbeat (`POST https://telemetry.miru.hononeko.app/v1/ping`) sending **only** `{"installationId":"<random-uuidv4>","version":"<version>"}` on a deterministic per-install UTC schedule (never on startup; skipped on `dev` builds and in-memory SQLite; no IPs, headers, server URLs, usernames, or media metadata stored). Set to `false` (or set `DO_NOT_TRACK=1`) to opt out completely — no `telemetry_state` row is created, the `version_telemetry` job is omitted, and the HTTP client is never initialized. Can also be toggled off in **Admin → Tasks**. Source: [`VersionTelemetryService.kt`](../miru-services/src/main/kotlin/app/hononeko/miru/service/VersionTelemetryService.kt), [`KtorTelemetrySender.kt`](../miru-app/src/main/kotlin/app/hononeko/miru/service/http/KtorTelemetrySender.kt), [`telemetry-worker/src/index.ts`](../telemetry-worker/src/index.ts). |
| `DO_NOT_TRACK` | *(unset)* | Standard opt-out flag (`1` or `true`, case-insensitive). Forces `TELEMETRY_ENABLED=false` (no installation ID generated/persisted, job omitted) without disabling `UPDATE_CHECK_ENABLED`. |
| `ENABLE_NOTIFICATIONS` | `true` | Enables Miru's in-app and Web Push notification subsystem (notification bus, Admin Notifications policy tab, user Settings Notifications tab, and Web Push subscription endpoints). Set to `false` to disable notifications cleanly at deployment level (outbound webhooks remain independent). |
| `WEB_PUSH_ENABLED` | `true` | Enables Web Push (VAPID) delivery for closed/suspended mobile PWAs when `ENABLE_NOTIFICATIONS=true` and `MIRU_ENCRYPTION_KEY` is configured. Makes zero outbound requests unless a user explicitly enables background browser notifications on a device. Set to `false` for air-gapped/LAN-only deployments. |
| `WEB_PUSH_SUBJECT` | `mailto:notifications@miru.hononeko.app` | RFC 8292 VAPID contact subject (`mailto:` or `https://` URI) included in push relay authorization tokens. |

## Database

| Variable | Default | Description |
| --- | --- | --- |
| `DB_ENGINE` | `sqlite` | `sqlite` or `postgres` (`postgresql` is accepted too). |
| `SQLITE_PATH` | `./data/miru.db`; `/data/miru.db` in the container image | Path of the SQLite database file. Must not be blank when `DB_ENGINE=sqlite`. |
| `SQLITE_READ_POOL_SIZE` | `4` | Maximum number of pooled read-only SQLite WAL connections for file-backed databases, at least 1. Ignored for `:memory:` databases, which share the single connection. |
| `DATABASE_URL` | *(none)* | JDBC URL, starting with `jdbc:postgresql://`, for example `jdbc:postgresql://postgres:5432/miru`. **Required** when `DB_ENGINE=postgres`. |
| `DATABASE_READ_URL` | *(defaults to `DATABASE_URL`)* | Optional PostgreSQL read-replica JDBC URL (`jdbc:postgresql://...`) used exclusively by the dedicated read-only pool (`readDatabase`). Leave unset to point the read pool at `DATABASE_URL`. |
| `DATABASE_USER` | *(none)* | PostgreSQL user. **Required** when `DB_ENGINE=postgres`. |
| `DATABASE_PASSWORD` 🔒 | *(none)* | PostgreSQL password. **Required** when `DB_ENGINE=postgres`. |
| `DATABASE_MAX_POOL_SIZE` | `10` | Maximum number of pooled PostgreSQL write connections, at least 1. |
| `DATABASE_READ_MAX_POOL_SIZE` | `10` | Maximum number of pooled read-only PostgreSQL connections (`default_transaction_read_only = on`), at least 1. |
| `DATABASE_STATEMENT_TIMEOUT_MS` | `30000` | Per-statement timeout, in milliseconds, enforced on PostgreSQL write-pool connections (`0` to `600000`; `0` disables). |
| `DATABASE_READ_STATEMENT_TIMEOUT_MS` | `60000` | Per-statement timeout, in milliseconds, enforced on PostgreSQL read-pool connections (`0` to `600000`; `0` disables). |
| `DATABASE_PG_BRIN_ENABLED` | `false` | Opt-in PostgreSQL `BRIN` index (`idx_playback_history_stopped_at_brin`, `pages_per_range = 32, autosummarize = on`) on `playback_history(stopped_at_ms)` created online via `CREATE INDEX CONCURRENTLY`, and automatically dropped online via `DROP INDEX CONCURRENTLY` if later set back to `false`. Recommended only for large (`>= 1M` plays) chronologically correlated PostgreSQL tables (`\|correlation\| >= 0.5`); see `docs/architecture/adr-002-postgres-brin-and-partitioning.md`. |
| `DB_SLOW_QUERY_MS` | `500` | Threshold, in milliseconds, above which database write transactions and analytics reads emit structured JSON `WARN` slow-query logs without SQL literals or PII (`0` to `60000`; `0` disables). |

Miru applies its database migrations on startup for both engines.

## Leader election

When `DB_ENGINE=postgres`, enabling leader election lets a new pod start up and pass `/readyz` as a standby follower during a Kubernetes `RollingUpdate` while only the pod holding the PostgreSQL advisory lock runs media-server watchers, stream guardrails, webhooks, and scheduled syncs.

| Variable | Default | Description |
| --- | --- | --- |
| `LEADER_ELECTION_ENABLED` | `false` | `true` enables PostgreSQL session-level advisory-lock leader election. Requires `DB_ENGINE=postgres` (SQLite deployments must use `Recreate` or `StatefulSet`). |
| `LEADER_ELECTION_LOCK_KEY` | `5569072940525633860` (`0x4D4952554C454144`) | Signed 64-bit PostgreSQL advisory lock key passed to `pg_try_advisory_lock`. Change only if sharing one PostgreSQL database with another Miru cluster using a different key. |
| `LEADER_ELECTION_RETRY_INTERVAL_SECONDS` | `1` | Seconds a standby follower waits between attempts to acquire the advisory lock (`1` to `60`). |
| `LEADER_ELECTION_HEALTH_CHECK_INTERVAL_SECONDS` | `5` | Seconds the active leader waits between verifying that its PostgreSQL session still holds the advisory lock (`1` to `60`). |

## Media servers

Miru can monitor multiple Plex and Jellyfin servers concurrently up to `MIRU_MAX_MEDIA_SERVERS`, combining servers in either or both ways:

- **Admin UI / API (default).** Sign in with Plex PIN OAuth, Jellyfin Quick Connect, or manual token/API-key connect (`POST /api/v1/admin/servers/connect`). Miru saves credentials encrypted with `MIRU_ENCRYPTION_KEY`.
- **Declarative environment variables (`MEDIA_SERVER_<KEY>_*`).** Declare one or more servers using a unique uppercase `<KEY>` (`[A-Z0-9_]+`, e.g. `HOME`, `PLEX_4K`, `STUDIO`). Declarative servers coexist with UI-added servers, keep their tokens out of the database (so declarative-only setups do not require `MIRU_ENCRYPTION_KEY`), and are read-only in the Admin UI (`PATCH`, disconnect, remove, and credential overwrites return `409 Conflict`).

> [!NOTE]
> Legacy 1.x singleton variables (`PLEX_URL`, `PLEX_TOKEN`, `JELLYFIN_URL`, `JELLYFIN_API_KEY`, and `PLEX_*`/`JELLYFIN_*` poll/WebSocket/client-ID variables) were removed in Miru 2.0 and now fail startup with a migration error. See [`docs/upgrading/2.0.md`](upgrading/2.0.md).

### Global media server defaults

| Variable | Default | Description |
| --- | --- | --- |
| `MEDIA_SERVERS_POLL_INTERVAL_SECONDS` | `20` | Default interval, in seconds, at which Miru re-fetches active sessions when a server's notification socket has been quiet. At least 5. Can be overridden per server. |
| `MEDIA_SERVERS_REQUEST_TIMEOUT_SECONDS` | `15` | Default HTTP request timeout, in seconds, for upstream media server API calls. From `5` to `120`. Can be overridden per server. |
| `MEDIA_SERVERS_WEBSOCKET_ENABLED` | `true` | `true` to receive live updates over each server's real-time WebSocket. `false` runs servers in polling-only mode by default. Can be overridden per server. |
| `MIRU_MAX_MEDIA_SERVERS` | `10` | Maximum number of simultaneously monitored media servers (declarative + UI-connected combined), from `1` to `50`. Exceeding this limit fails startup for declarative servers and returns `409 Conflict` when adding servers via the Admin UI/API. |
| `PLEX_TV_BASE_URL` | `https://plex.tv` | Base URL of the plex.tv API, used for sign-in, server discovery, users and avatars. Change it only to route plex.tv traffic through a proxy or a test double. |
| `ENABLE_MUSIC` | `false` | `true` enables music tracking across built-in servers (Plex/Plexamp, Jellyfin, Silo), music libraries & bundles, live music details, `Top Artists` analytics (`GET /api/v1/stats/top?entity=artists`), Wrapped music highlights, Tautulli compat `top_music`/`popular_music`, and dedicated music providers (`navidrome`, `opensubsonic`). When `false`, existing music libraries and `track` history are preserved in the database without recording new music streams or syncing `artist` libraries (logging a startup `WARN` if legacy music data exists), music provider runtimes are skipped, declarative music server declarations fail startup, and probe/connect/top-artists/live-music-details return `409 Conflict`. *(Renamed from unreleased `ENABLE_MUSIC_SERVERS` in 2.11.)* |
| `ENABLE_LIVE_TV` | `false` | `true` enables Live TV tracking across Plex and Jellyfin (DVR / Live TV tuners), the Live TV dashboard section, `Top Channels` analytics (`GET /api/v1/stats/top?entity=channels`), and dedicated Live TV providers (`dispatcharr`). When `false`, existing Live TV history is preserved without recording new Live TV sessions, Live TV provider runtimes are skipped (with any stale active sessions cleared on boot), declarative Live TV server declarations fail startup, and probe/connect/top-channels return `409 Conflict`. *(Renamed from unreleased `ENABLE_LIVE_TV_SERVERS` in 2.11.)* |

### Declarative media servers (`MEDIA_SERVER_<KEY>_*`)

Repeat these variables with any unique `<KEY>` (uppercase letters, digits, and single underscores, e.g. `MEDIA_SERVER_HOME_TYPE`, `MEDIA_SERVER_STUDIO_TYPE`). Unknown `MEDIA_SERVER_*` suffixes fail startup immediately.

| Variable | Default | Description |
| --- | --- | --- |
| `MEDIA_SERVER_<KEY>_TYPE` | *(required)* | Server provider type: `plex`, `jellyfin`, or `silo` (plus `navidrome` / `opensubsonic` when `ENABLE_MUSIC=true`, and `dispatcharr` when `ENABLE_LIVE_TV=true`). |
| `MEDIA_SERVER_<KEY>_URL` | *(required)* | Base URL of the media server, for example `http://plex:32400`, `http://jellyfin:8096`, or `http://silo:8080`. Must be an `http://` or `https://` URL. |
| `MEDIA_SERVER_<KEY>_TOKEN` 🔒 | *(required for token auth)* | Authentication token or API key (Plex `X-Plex-Token`, Jellyfin/Silo API key, Dispatcharr Personal API Key `X-API-Key`, or OpenSubsonic/Navidrome API key). Mutually exclusive with `_USERNAME`/`_PASSWORD`. Kept in memory only and never persisted to the database. |
| `MEDIA_SERVER_<KEY>_USERNAME` | *(required for password auth)* | Username for providers supporting username/password authentication (e.g. `navidrome`, `opensubsonic`, `dispatcharr`). Must be paired with `MEDIA_SERVER_<KEY>_PASSWORD` and cannot be combined with `_TOKEN`. |
| `MEDIA_SERVER_<KEY>_PASSWORD` 🔒 | *(required for password auth)* | Password for providers supporting username/password authentication. Must be paired with `MEDIA_SERVER_<KEY>_USERNAME`. Kept in memory only and never persisted to the database. |
| `MEDIA_SERVER_<KEY>_NAME` | *(upstream name)* | Optional display name override (max 128 characters). Defaults to the server's friendly name. |
| `MEDIA_SERVER_<KEY>_SLUG` | *(auto-generated)* | Optional persistent URL-safe slug (`^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$`) for external integrations. Must be unique across servers. |
| `MEDIA_SERVER_<KEY>_EXTERNAL_URL` | *(none)* | Optional public `http://` or `https://` URL shown in deep links and webhook payloads. |
| `MEDIA_SERVER_<KEY>_POLL_INTERVAL_SECONDS` | `MEDIA_SERVERS_POLL_INTERVAL_SECONDS` | Optional per-server polling interval override, in seconds. At least 5. |
| `MEDIA_SERVER_<KEY>_REQUEST_TIMEOUT_SECONDS` | `MEDIA_SERVERS_REQUEST_TIMEOUT_SECONDS` | Optional per-server HTTP request timeout override, in seconds. From `5` to `120`. |
| `MEDIA_SERVER_<KEY>_WEBSOCKET_ENABLED` | `MEDIA_SERVERS_WEBSOCKET_ENABLED` | Optional per-server WebSocket toggle (`true` or `false`). |
| `MEDIA_SERVER_<KEY>_CLIENT_IDENTIFIER` | *(generated / `miru`)* | Optional client/device identifier presented to the media server. |
| `MEDIA_SERVER_<KEY>_ALLOW_SELF_LINKING` | `false` | Optional opt-in (`true` or `false`) allowing viewers to link their own media profiles via passwordless verification (supported for `plex`, `jellyfin`, and `silo`; rejected on unsupported server types). |

## Security

| Variable | Default | Description |
| --- | --- | --- |
| `MIRU_ENCRYPTION_KEY` 🔒 | *(none)* | Key that encrypts media server credentials saved from the Admin UI, webhook secrets, and stateless OIDC transaction cookies. At least 32 characters when set, for example `openssl rand -base64 48`. Keep it stable: credentials saved with one key can't be read with another. |

## Playback history

| Variable | Default | Description |
| --- | --- | --- |
| `MIN_PLAY_DURATION_SECONDS` | `120` | Plays shorter than this, in seconds, are not recorded in the history. At least 0. |
| `RESUME_MERGE_WINDOW_SECONDS` | `120` | When a user resumes the same item on the same player within this many seconds of stopping, Miru extends the earlier history entry instead of adding a new one (skipping completed restarts from the beginning). `0` turns all resume and continuation merging off. |
| `CONTINUATION_MERGE_WINDOW_SECONDS` | `1800` | Extended window, in seconds, for merging paused/disconnected movie or episode continuations on the same player when playback resumes near the previous stop offset (avoiding false merges on rewatches or restarts from the beginning). `0` disables extended continuation merging while keeping `RESUME_MERGE_WINDOW_SECONDS`. |
| `WATCHED_THRESHOLD_PERCENT` | `85` | Progress, in percent, at which a play counts as watched. From 1 to 100. Also the default for Tautulli imports. |

## Stats cache

Miru keeps pre-serialized, pre-gzipped results of stats requests (overview, user, heatmap, clients, transcode-causes, wrapped, and storage-roi) in memory. Playback commits and library syncs invalidate only affected server/viewer or storage-ROI entries; account, RBAC, server, bulk-import, and HA leadership changes perform immediate hard invalidation. Coarse queries (`365d`, `all`, `wrapped`, `storage-roi`) can serve briefly stale payloads within `STATS_CACHE_SWR_SECONDS` while coalescing a single background refresh.

| Variable | Default | Description |
| --- | --- | --- |
| `STATS_CACHE_MAX_MB` | `16` | Memory, in MiB, for cached stats results, estimated from their size. From 0 to 1024; `0` turns the cache off. A single result larger than a quarter of this is not cached. |
| `STATS_CACHE_TTL_SECONDS` | `300` | The longest, in seconds, that a cached stats result is kept, from 1 to 86400. It bounds how far rolling ranges such as the last 7 days lag behind the clock, and how soon changes made outside the running server show, such as the `import` command run against its database. |
| `STATS_CACHE_SWR_SECONDS` | `30` | Bounded stale-while-revalidate grace window, in seconds, for coarse analytics queries (`365d`, `all`, `wrapped`, `storage-roi`) after TTL expiry or soft playback mutations (`0` to `3600`; `0` disables SWR). Library syncs hard-invalidate affected `storage-roi` entries immediately; security, account-link, server, and HA leadership changes always hard-invalidate all entries immediately. |
| `ANALYTICS_MAX_CONCURRENT_READS` | `4` | Maximum number of concurrent uncached analytics computations (`overview`, `clients`, `transcode-causes`, `heatmap`, `wrapped`, `highlights`, `storage-roi`), from 1 to 64. Cache hits and coalesced requests do not consume permits. |
| `ANALYTICS_READ_ACQUIRE_TIMEOUT_MS` | `5000` | Maximum time, in milliseconds, an uncached analytics request waits for a concurrency bulkhead permit before shedding with HTTP `503 Service Unavailable` and `Retry-After` (`0` to `60000`). |

## Artwork cache

Miru caches proxied and locally compressed artwork thumbnails in a bounded in-memory L1 cache backed by an optional bounded on-disk L2 LRU cache. Access checks always run before any cache read.

| Variable | Default | Description |
| --- | --- | --- |
| `ARTWORK_CACHE_MAX_MB` | `16` | In-memory L1 artwork cache budget in MiB (0 to 512; `0` disables L1 caching). |
| `ARTWORK_CACHE_TTL_SECONDS` | `86400` | L1 in-memory artwork cache TTL in seconds (60 to 604800; default 24 hours). |
| `ARTWORK_CACHE_NEGATIVE_TTL_SECONDS` | `300` | Short TTL in seconds for negative-caching upstream `404 Not Found` artwork misses (0 to 3600; `0` disables negative caching). |
| `ARTWORK_CACHE_DISK_MAX_MB` | `128` | On-disk L2 artwork cache budget in MiB (0 to 4096; `0` disables disk caching). |
| `ARTWORK_CACHE_DISK_TTL_SECONDS` | `604800` | On-disk L2 artwork cache TTL in seconds (60 to 2592000; default 7 days). |
| `ARTWORK_CACHE_DISK_DIR` | *(auto)* | Optional directory for the L2 disk cache. Defaults to `<sqlite-dir>/cache/artwork` on SQLite (persistent on `/data`), or a writable non-`tmpfs` `/data/cache/artwork` on PostgreSQL. Never auto-defaults to `tmpfs` or the system temp directory. |
| `MIRU_IMAGE_LIB_PATH` | `-Dmiru.image.lib.path`, else `/opt/miru/native/libmiru_img.so` | Optional path to Miru's native Rust artwork resizing library (`libmiru_img.so`). When set, overrides the JVM `-Dmiru.image.lib.path` property; if the library is absent, Miru falls back to upstream artwork delivery. |

## Tautulli API

| Variable | Default | Description |
| --- | --- | --- |
| `ENABLE_TAUTULLI_COMPAT_API` | `false` | `true` answers the part of Tautulli's API that Kometa, Seerr, Maintainerr, Homepage, Homarr, and Home Assistant use at `/tautulli/{serverRef}/api/v2`. See [Tautulli API](tautulli-api.md). |

## Media requests, reported issues & external integrations

| Variable | Default | Description |
| --- | --- | --- |
| `ENABLE_MEDIA_REQUESTS` | `true` | Enables unified Media Requests (the `/requests` queue, Request Funnel, Zombie Requests, Personal Requests, Media Details provenance, request notifications, and `media_requests_sync`). When `false`, request endpoints fail closed with `409 Conflict`, the sync job is omitted, and existing cached rows are preserved hidden in the database. |
| `MEDIA_REQUESTS_ALLOW_TRIAGE` | `true` | Immutable deployment setting controlling whether Miru may execute inline request triage mutations (approve, decline, retry, cancel) upstream on Seerr or Silo. Set to `false` to lock Miru view-only across all admins and API keys. |
| `ENABLE_REPORTED_ISSUES` | `true` | Enables unified Reported Issues (the `/issues` queue, detail diagnostics, Media Details open-issues card, issue notifications, and `reported_issues_sync`). When `false`, issue endpoints fail closed with `409 Conflict`, the sync job is omitted, and existing cached rows are preserved hidden in the database. |
| `ENABLE_SEERR_INTEGRATION` | `false` | `true` enables the Seerr (Overseerr / Jellyseerr / Seerr) outbound integration endpoints and Admin configuration UI. When `false`, Seerr endpoints fail closed with `409 Conflict` and no Seerr client is initialized. |
| `SEERR_URL` | *(unset)* | Optional declarative Seerr base URL (e.g., `http://seerr.local:5055`). Setting any `SEERR_*` variable switches Seerr to read-only env-managed mode (requiring `ENABLE_SEERR_INTEGRATION=true`, `SEERR_URL`, and `SEERR_API_KEY`; no `MIRU_ENCRYPTION_KEY` required). |
| `SEERR_API_KEY` 🔒 | *(unset)* | Seerr API key (1–1024 printable characters). Required when declaring Seerr via `SEERR_*` variables; never persisted to the database or logged. |
| `SEERR_EXTERNAL_URL` | *(unset)* | Optional browser-reachable Seerr URL for "Open in Seerr" links when Seerr is declared via environment variables. |
| `SEERR_SHOW_EXTERNAL_URL_TO_VIEWERS` | `false` | When `true` (requires `SEERR_EXTERNAL_URL`), shows "Open in Seerr" links to non-admin viewers on their own requests. |
| `SEERR_REQUESTS_ENABLED` | `true` | Enables Media Requests syncing and display from the declaratively configured Seerr instance (subject to `ENABLE_MEDIA_REQUESTS=true`). |
| `SEERR_ISSUES_ENABLED` | `true` | Enables Reported Issues syncing and display from the declaratively configured Seerr instance (subject to `ENABLE_REPORTED_ISSUES=true`). |

## Tautulli import

| Variable | Default | Description |
| --- | --- | --- |
| `TAUTULLI_MAX_IMPORT_BYTES` | `1073741824` (1 GiB) | Maximum uncompressed `tautulli.db` size in bytes accepted by the chunked import endpoints, from `1048576` (1 MiB) to `4294967296` (4 GiB). |
| `TAUTULLI_IMPORT_TMP_DIR` | *(auto)* | Staging directory for chunked Tautulli database uploads and decompression. When unset, SQLite deployments stage under `<sqliteParent>/.miru-import-tmp` (the persistent `/data` volume) if writable, and PostgreSQL or in-memory SQLite deployments fall back to `<java.io.tmpdir>/miru-import-tmp`. |

## Database backups

Built-in hot backups (`VACUUM INTO`, verified with `PRAGMA quick_check` and stored gzip-compressed) apply to file-backed SQLite deployments. See [Backups & Restore](backups.md) for offline restore steps and PostgreSQL guidance.

| Variable | Default | Description |
| --- | --- | --- |
| `BACKUP_DIR` | `<sqlite-dir>/backups` (typically `/data/backups`) | Optional persistent directory where SQLite backup archives (`.db.gz`) and metadata sidecars (`.meta.json`) are stored. Refuses `tmpfs` mounts to prevent container memory exhaustion. Ignored on PostgreSQL and in-memory SQLite. |
| `BACKUP_AUTO_ENABLED` | `true` | Enables the built-in `database_backup` scheduled job on file-backed SQLite deployments. Ignored on PostgreSQL and in-memory SQLite. |
| `BACKUP_SCHEDULE_CRON` | `0 3 * * *` | Default 5-field UTC cron schedule for automatic SQLite backups (daily at 03:00 UTC). Can be overridden at runtime in **Admin → Backups** or **Admin → Tasks**. |
| `BACKUP_RETENTION_COUNT` | `7` | Default maximum number of automatic (`SCHEDULED`) backups to keep (`0` to `365`; `0` disables count pruning). Manual backups are never auto-pruned. At least one of `BACKUP_RETENTION_COUNT` or `BACKUP_RETENTION_DAYS` must be `>= 1` when `BACKUP_AUTO_ENABLED=true`. |
| `BACKUP_RETENTION_DAYS` | `30` | Default maximum age in days for automatic (`SCHEDULED`) backups (`0` to `3650`; `0` disables age pruning). Always keeps at least the newest successful scheduled backup. |
| `BACKUP_S3_ENABLED` | `false` | Enables declarative S3-compatible off-site backups (AWS S3, Cloudflare R2, Backblaze B2, MinIO, Garage, Ceph RGW). When any S3 target env var (`BACKUP_S3_ENABLED`, `BACKUP_S3_ENDPOINT`, `BACKUP_S3_BUCKET`, `BACKUP_S3_ACCESS_KEY_ID`, `BACKUP_S3_SECRET_ACCESS_KEY`) is set, S3 configuration is read-only in the Admin UI; leave unset to configure S3 in **Admin → Backups** (encrypted at rest with `MIRU_ENCRYPTION_KEY`). |
| `BACKUP_S3_ENDPOINT` | *(none)* | S3 endpoint URL (e.g. `https://s3.us-east-1.amazonaws.com`, `https://<account>.r2.cloudflarestorage.com`, or `http://minio.storage.svc:9000`). Blocks loopback, link-local, and cloud metadata endpoints. Required when `BACKUP_S3_ENABLED=true`. |
| `BACKUP_S3_REGION` | `us-east-1` | AWS SigV4 signing region (e.g. `us-east-1`, or `auto` for Cloudflare R2). |
| `BACKUP_S3_BUCKET` | *(none)* | Target S3 bucket name (`3`–`63` lowercase letters, digits, hyphens, or dots). Required when `BACKUP_S3_ENABLED=true`. |
| `BACKUP_S3_PREFIX` | `miru/backups/` | Object key prefix inside the bucket (trailing `/` normalized automatically). |
| `BACKUP_S3_ACCESS_KEY_ID` 🔒 | *(none)* | S3 access key ID. Required when `BACKUP_S3_ENABLED=true`. |
| `BACKUP_S3_SECRET_ACCESS_KEY` 🔒 | *(none)* | S3 secret access key. Required when `BACKUP_S3_ENABLED=true`. Never logged or returned in API responses. |
| `BACKUP_S3_FORCE_PATH_STYLE` | `false` | `true` uses path-style URLs (`endpoint/bucket/key`) instead of virtual-hosted style (`bucket.endpoint/key`). Required for MinIO, Garage, SeaweedFS, and many self-hosted S3 servers. |
| `BACKUP_S3_STORAGE_MODE` | `mirror` | `mirror` keeps both the local copy and the S3 copy; `upload_only` removes the local archive only after the S3 upload completes cleanly. |
| `BACKUP_S3_CLIENT_ENCRYPTION` | `false` | `true` encrypts archives with constant-memory streaming AES-256-GCM (`MIRUENC1`, `.db.gz.enc`) before uploading to S3. Requires `BACKUP_S3_ENCRYPTION_KEY` or `MIRU_ENCRYPTION_KEY`. Decrypt offline with `miru backup decrypt`. |
| `BACKUP_S3_ENCRYPTION_KEY` 🔒 | *(inherits `MIRU_ENCRYPTION_KEY`)* | Optional dedicated key (at least 32 characters) for client-side S3 archive encryption so backup archive keys can be rotated independently of DB credential encryption. |
| `BACKUP_S3_RETENTION_COUNT` | *(inherits `BACKUP_RETENTION_COUNT`)* | Optional max number of scheduled backups to retain in S3 (`0` to `365`; `0` disables count pruning). Manual backups and non-Miru objects are never pruned. |
| `BACKUP_S3_RETENTION_DAYS` | *(inherits `BACKUP_RETENTION_DAYS`)* | Optional max age in days for scheduled backups in S3 (`0` to `3650`; `0` disables age pruning). Always keeps at least the newest scheduled backup. |

## Prometheus metrics

| Variable | Default | Description |
| --- | --- | --- |
| `METRICS_ENABLED` | `false` | `true` exposes Miru telemetry in Prometheus text format (`0.0.4`) at `GET /metrics`. Disabled by default so unauthenticated metrics are not exposed unless opted in. |
| `METRICS_HOST` | `0.0.0.0` | Address the dedicated metrics listener binds to when `METRICS_PORT` differs from `MIRU_PORT`. |
| `METRICS_PORT` | `9090` | Port for `/metrics`, from 1 to 65535. When different from `MIRU_PORT`, Miru starts a dedicated internal Netty listener serving only `GET /metrics`; when equal to `MIRU_PORT`, `/metrics` is mounted on the main HTTP server. |

## Stream Guardrails

Automated stream guardrails default to `disabled`. Setting a rule's mode to `warn` runs it in dry-run mode (recording structured warnings and audit log entries without terminating Plex sessions), while `enforce` automatically terminates matching Plex streams and sends the configured message to the viewer. Rules can also be adjusted at runtime from the Admin Console.

| Variable | Default | Description |
| --- | --- | --- |
| `GUARDRAIL_4K_TRANSCODE_MODE` | `disabled` | `disabled`, `warn` (dry-run), or `enforce` for 4K/UHD video transcode protection. Audio-only transcodes of 4K direct-stream video do not trigger this rule. |
| `GUARDRAIL_4K_TRANSCODE_MESSAGE` | `4K video transcoding is disabled on this server. Please select Direct Play or a 1080p version.` | Message displayed on the viewer's Plex client when terminated by the 4K transcode guardrail (max 500 characters). |
| `GUARDRAIL_PAUSED_TIMEOUT_MODE` | `disabled` | `disabled`, `warn` (dry-run), or `enforce` for streams paused longer than the configured threshold. |
| `GUARDRAIL_PAUSED_TIMEOUT_MINUTES` | `30` | Continuous pause duration threshold in minutes (`1` to `1440`). Resets when playback resumes. |
| `GUARDRAIL_PAUSED_TIMEOUT_MESSAGE` | `Your stream was terminated because it remained paused for too long.` | Message displayed on the viewer's Plex client when terminated for remaining paused too long (max 500 characters). |
| `GUARDRAIL_CONCURRENT_STREAMS_MODE` | `disabled` | `disabled`, `warn` (dry-run), or `enforce` for enforcing a per-user simultaneous stream limit. |
| `GUARDRAIL_CONCURRENT_STREAMS_MAX` | `2` | Maximum concurrent active streams allowed per media server user (`users.id`, `1` to `50`). Evaluated independently per media server user even when multiple server profiles are linked to one Miru account. Excess newest streams are targeted first. |
| `GUARDRAIL_CONCURRENT_STREAMS_MESSAGE` | `You have exceeded the maximum number of simultaneous streams allowed for your account.` | Message displayed on the viewer's Plex client when terminated for exceeding the concurrent stream limit (max 500 characters). |

## Authentication

| Variable | Default | Description |
| --- | --- | --- |
| `AUTH_MODE` | `local` | `local` (username and password), `oidc` (single sign-on) or `none` (no login; only for local development or trusted networks). In `none` mode Miru backs requests with a persisted single-admin account (reusing an existing active admin when switching from `local`/`oidc`, or auto-provisioning one that promotes in-place when you later enable `local` or `oidc`), so API keys, preferences, display name, avatar, media links, and personal highlights persist seamlessly across mode changes. |
| `AUTH_SESSION_SECRET` 🔒 | *(none)* | Key that signs session cookies. At least 32 characters, for example `openssl rand -base64 48`. **Required** unless `AUTH_MODE=none`. Changing it signs everyone out. |
| `AUTH_ALLOW_LOCAL_LOGIN` | `true` | With `AUTH_MODE=local`, `false` turns off username and password logins, leaving single sign-on (which then must be enabled with `OIDC_ENABLED=true`). Local logins are always off with `AUTH_MODE=oidc`. |
| `MIRU_ADMIN_USERNAME` | *(none)* | Creates this admin account on startup if there is no admin, as an alternative to the first-run setup page, which is only available before the first account exists. Set it together with `MIRU_ADMIN_PASSWORD`. Ignored when local logins are off. |
| `MIRU_ADMIN_PASSWORD` 🔒 | *(none)* | Password for `MIRU_ADMIN_USERNAME`: at least 12 characters, with an uppercase letter, a lowercase letter and a digit. Used only to create the account; changing it later has no effect. |
| `AUTH_COOKIE_SECURE` | `auto` | Controls the `Secure` attribute on session and OIDC cookies. `auto` sets `Secure` when the request arrives over TLS or includes `X-Forwarded-Proto=https` / `Forwarded: proto=https`; `true` (`always`) always sets `Secure`; `false` (`never`) omits `Secure` (only for plain-HTTP local development). |
| `AUTH_RATE_LIMIT_ENABLED` | `true` | Enables fixed-window rate limiting on `/api/v1/auth/login`, `/api/v1/auth/setup`, `/api/v1/auth/me/password`, `/api/v1/auth/oidc/login`, and `/api/v1/auth/oidc/callback` (`429 Too Many Requests` + `Retry-After`). |
| `AUTH_RATE_LIMIT_WINDOW_SECONDS` | `60` | Rate-limit fixed window duration in seconds. |
| `AUTH_RATE_LIMIT_LOGIN_MAX_ATTEMPTS` | `20` | Maximum `/api/v1/auth/login` requests per client IP within `AUTH_RATE_LIMIT_WINDOW_SECONDS`. |
| `AUTH_RATE_LIMIT_ACCOUNT_MAX_FAILURES` | `10` | Maximum failed password attempts per username within `AUTH_RATE_LIMIT_WINDOW_SECONDS`. |
| `AUTH_RATE_LIMIT_SETUP_MAX_ATTEMPTS` | `10` | Maximum `/api/v1/auth/setup` attempts per client IP within `AUTH_RATE_LIMIT_WINDOW_SECONDS`. |

When `AUTH_MODE` is not `none`, at least one login method (local or single sign-on) must be enabled.

## Single sign-on (OIDC)

Single sign-on is on with `AUTH_MODE=oidc`, or with `AUTH_MODE=local` and `OIDC_ENABLED=true` to offer it next to local logins. Register `https://<your-host>/api/v1/auth/oidc/callback` as the redirect URI with your provider.

| Variable | Default | Description |
| --- | --- | --- |
| `OIDC_ENABLED` | `true` with `AUTH_MODE=oidc`, otherwise `false` | Turns on single sign-on. Must not be `false` when `AUTH_MODE=oidc`. |
| `OIDC_ISSUER_URL` | *(none)* | Issuer URL of your provider, for example `https://auth.example.com/application/o/miru/`. **Required** when single sign-on is on. |
| `OIDC_CLIENT_ID` | *(none)* | Client ID registered with your provider. **Required** when single sign-on is on. |
| `OIDC_CLIENT_SECRET` 🔒 | *(none)* | Client secret, if your provider issues one. |
| `OIDC_REDIRECT_URI` | *(none)* | Miru's callback URL, `https://<your-host>/api/v1/auth/oidc/callback`. **Required** when single sign-on is on. |
| `OIDC_DISPLAY_NAME` | `SSO` | Label of the single sign-on button on the login page. |
| `OIDC_SCOPES` | `openid,profile,email,groups` | Scopes to request, separated by commas or spaces. |
| `OIDC_GROUPS_CLAIM` | `groups` | Claim that lists the user's groups. |
| `OIDC_ADMIN_GROUPS` | *(none)* | Comma-separated groups whose members sign in as `ADMIN`. Once an admin sets the role of an account, Miru stops changing it until the admin hands it back to the groups. |
| `OIDC_USER_GROUPS` | *(none)* | Comma-separated groups whose members sign in as `USER`, with the same exception as for the admin groups. Users in neither these nor the admin groups are refused, whatever role an admin set. At least one group must be set across `OIDC_ADMIN_GROUPS` and `OIDC_USER_GROUPS`. |
| `OIDC_AUTO_LINK_BY_EMAIL` | `true` | Automatically links SSO accounts to the Plex users with the same verified email address, which scopes what a `USER` account sees. Only an email the identity provider marks as verified (`email_verified`, from the ID token or userinfo) is used, and an account without one is unlinked. Sign-in records the email and whether it is verified; links are recomputed when that changes and after every hourly Plex user sync. Once an admin edits an account's links, Miru stops changing them until the admin switches the account back to email linking. Set to `false` to disable automatic email linking. |
| `OIDC_POST_LOGOUT_REDIRECT_URI` | *(none)* | Where your provider sends the browser after logout, for example `https://<your-host>/login`. Must be an `http://` or `https://` URL. |

## Logging

Miru logs JSON lines to standard output.

| Variable | Default | Description |
| --- | --- | --- |
| `LOG_LEVEL` | `INFO` | Log level for Miru's own loggers (`app.hononeko.miru`): `TRACE`, `DEBUG`, `INFO`, `WARN` or `ERROR`. |
| `ROOT_LOG_LEVEL` | `INFO` | Log level for everything else, such as Ktor, HikariCP and Flyway. This includes the request log (`io.ktor.server.Application`), which logs passing `GET /readyz` probes at `DEBUG` and failing ones at `INFO`, and leaves out `/healthz`. |

## Container image

| Variable | Default | Description |
| --- | --- | --- |
| `JDK_JAVA_OPTIONS` | `-XX:+UseCompactObjectHeaders -XX:+UseG1GC -XX:InitialHeapSize=32m -XX:MaxRAMPercentage=50.0 -XX:ErgoHeapSizeLimit=512m -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=25 -XX:G1PeriodicGCInterval=30000 -XX:-G1PeriodicGCInvokesConcurrent -XX:G1PeriodicGCSystemLoadThreshold=0.0 -XX:ReservedCodeCacheSize=48m -XX:MaxDirectMemorySize=48m -XX:+ExitOnOutOfMemoryError` | Standard JVM environment variable read directly by the Java launcher (no shell required), tuned with JDK 25 Compact Object Headers, bounded ergonomic heap defaults (`32m` initial, `512m` ceiling on unbounded hosts, `50%` of smaller cgroup limits), and G1 periodic heap uncommit. Setting it replaces the defaults, so repeat any you want to keep. |
| `MALLOC_ARENA_MAX` | `2` | Caps glibc malloc arenas to limit off-heap native memory fragmentation under concurrent requests. |
| `MALLOC_TRIM_THRESHOLD_` | `65536` | Encourages glibc `malloc` to return freed native memory pages to the OS sooner. |
| `MIRU_BUILD_VERSION` | `${VERSION}` build arg (`dev` by default) | Container image version (`org.opencontainers.image.version`) baked into runtime `ENV` at build and release-promotion time. Takes precedence over `MIRU_VERSION` so stale `.env` variables cannot skew `/healthz`, update checks, or telemetry while preserving zero-layer RC promotion and build caching. |

The container image pairs a trimmed `jlink` Java runtime with Google Distroless `base-nossl-debian13:nonroot` (no shell, package manager, coreutils, or OpenSSL). The JRE, application JAR, static web assets, and pre-extracted SQLite native library (`/opt/miru/native/libsqlitejdbc.so`) are owned by `root` and read-only to the runtime user (`10001:10001`), which only owns `/data`. Because `libsqlitejdbc.so` is pre-extracted at build time rather than unpacked into `/tmp` at startup, `/tmp` can be mounted non-executable (`--read-only --tmpfs /tmp:noexec,nosuid,nodev`).
