# Domain: HTTP API, Services, Webhooks & Importers

Scope: `http/`, `service/`, `analytics/` (`http/`, `service/`, `cache/`), `webhook/`, `importer/`, and the OpenAPI contract. All routes are
mounted in `Application.kt` (`miruModule` / `registerAuthenticatedRoutes`). Adding an endpoint:
`flows/add-api-endpoint.md`.

## HTTP Route Modules (`src/main/kotlin/app/hononeko/miru/http/` & `src/main/kotlin/app/hononeko/miru/analytics/http/`)

| Route File | URL Prefix / Paths | Auth Tier | Backing Service / DTOs |
|---|---|---|---|
| `SystemRoutes.kt` | `/healthz`, `/readyz`, `/api/v1/openapi.yaml`, `/api/v1/admin/system/update` | Probes (unscoped), `publicApi` (OpenAPI), `requireAdmin` (`/admin/system/update`) | `ReadinessService`, `ReleaseCheckService`, `SystemUpdateDtos.kt`; serves `src/main/resources/openapi/openapi.yaml` |
| `MetricsRoutes.kt` | `/metrics` | Public (opt-in; separate port by default) | `MiruMetricsService`; dedicated Netty server if `METRICS_PORT != MIRU_PORT` |
| `AuthRoutes.kt` | `/api/v1/auth/*` (incl. `/me/profile`, `/me/avatar`, `/me/preferences`, `/me/password`), `/api/v1/admin/accounts/*`, `/api/v1/admin/api-keys/*` | `publicApi` (`LOCAL_LOGIN`/`OIDC` gated where applicable), `requireAuth` (`/me*`, `LOCAL_LOGIN` on `/me/password`), `requireAdmin` (accounts/keys, `LOCAL_LOGIN` on `POST /accounts` & `/{id}/activate`) | `AuthService`, `OidcAuthService`, `AuthRateLimiter`, `AuthDtos.kt` |
| `ServerRoutes.kt` | `/api/v1/servers`, `/api/v1/admin/servers/*` | Auth (list), `ADMIN` (status/connect/edit/disconnect/delete) | `MediaServerStatusService`, `MediaServerOnboardingService`, `MediaServerManagementService`, `ServerDtos.kt` |
| `PlexOAuthRoutes.kt` | `/api/v1/admin/plex/*` | `ADMIN` | `PlexOAuthService`, `PlexOAuthDtos.kt` |
| `JellyfinQuickConnectRoutes.kt` | `/api/v1/admin/jellyfin/*` | `ADMIN` | `JellyfinQuickConnectService`, `JellyfinQuickConnectDtos.kt` |
| `StreamsAndUsersRoutes.kt` | `/api/v1/streams`, `/api/v1/streams/events` (SSE), `/api/v1/users`, `/api/v1/users/{id}` (`GET`/`PATCH`) | Auth (`USER` scoped to linked IDs), `ADMIN` (`GET /users`, `PATCH /users/{id}`) | `StreamsAndUsersService`, `SessionEventFrames.kt` (encode-once fan-out), `ServerStatusFrames.kt` (`server_status` push), `StreamsAndUsersDtos.kt` |
| `StreamControlRoutes.kt` | `/api/v1/streams/{sessionId}/terminate`, `/api/v1/admin/guardrails/*` | `ADMIN` | `StreamControlService`, `StreamControlDtos.kt` |
| `analytics/http/HistoryStatsRoutes.kt` | `/api/v1/history*`, `/api/v1/stats/{overview,heatmap,clients,transcode-causes,highlights/current,wrapped/{year}}`, `/api/v1/users/{id}/stats` | Auth (`USER` scoped to linked IDs) | `AnalyticsServices` (`HistoryQueryService`, `StatsOverviewService`, `WrappedStatsService`, `PersonalHighlightsService`), `HistoryStatsDtos.kt` |
| `LibraryRoutes.kt` | `/api/v1/libraries*`, `/api/v1/libraries/recent`, `/api/v1/libraries/hygiene`, `/api/v1/libraries/storage-roi`, `/api/v1/libraries/sync` | Auth (section-scoped), `ADMIN` (`POST /sync`, `GET /hygiene`, `GET /storage-roi`, `GET /{id}/storage-roi`, `GET /{id}/stale`) | `LibraryQueryService`, `LibrarySyncTrigger`, `LibraryDtos.kt` |
| `MediaDetailsRoutes.kt` | `/api/v1/media/{ratingKey}` | Auth (section-scoped via `MediaSectionAccessChecker`) | `MediaDetailsService`, `MediaDetailsDtos.kt` |
| `ArtworkRoutes.kt` | `/api/v1/media/{ratingKey}/{thumb,art}`, `/api/v1/users/{id}/avatar` | Auth (section/user-scoped) | `ArtworkProxyService` |
| `WebhookRoutes.kt` | `/api/v1/admin/webhooks*` | `ADMIN` | `WebhookService`, `WebhookDtos.kt` |
| `ScheduledJobRoutes.kt` | `/api/v1/admin/jobs*` | `ADMIN` (`PATCH`/`POST` also `leaderOnly`) | `ScheduledJobService`, `ScheduledJobDtos.kt` |
| `AdminImportRoutes.kt` | `/api/v1/admin/imports/tautulli*`, `/api/v1/admin/imports/tracearr*` (Tautulli multipart/chunked `/uploads*` & `/jobs/{jobId}`; Tracearr `/inspect` & async `/jobs*`) | `ADMIN` | `TautulliImporterService`, `TautulliImportJobManager`, `TracearrImporterService`, `TracearrImportJobManager` (Tautulli legacy 256 MiB multipart + 8 MiB chunked staging up to 1 GiB; Tracearr Public API v2 inspect/map/async polling) |
| `TautulliCompatRoutes.kt` | `/tautulli/{serverRef}/api/v2`, `/tautulli/{serverRef}/info` (opt-in `ENABLE_TAUTULLI_COMPAT_API`) | `requireApiKey(MiruRole.ADMIN, queryParam = "apikey")` (`/api/v2`), `publicApi` (`/info` redirect) | `TautulliCompatService`, `TautulliCompatJson.kt`; per-Plex-server Kometa, Seerr, Maintainerr, Homepage, Homarr & Home Assistant compat envelope + Seerr deep-link redirect, see `docs/tautulli-api.md` |
| `StaticWebRoutes.kt` | `/{path...}` (when `STATIC_WEB_DIR` has `index.html`) | Public (SPA shell fallback, reserves `api`/`healthz`/`readyz`/`tautulli`) | Precompressed `.br`/`.gz` negotiation + immutable asset caching |

Exact paths for route modules: `src/main/kotlin/app/hononeko/miru/http/<File>.kt` (shared DTO helpers in `HttpDtoSupport.kt`) and `src/main/kotlin/app/hononeko/miru/analytics/http/<File>.kt`.

## Services (`src/main/kotlin/app/hononeko/miru/service/` & `src/main/kotlin/app/hononeko/miru/analytics/`)

| File | Responsibility |
|---|---|
| `StreamsAndUsersService.kt` | Active stream list/DTO mapping (joins live technical info), user directory, user detail, admin alias updates |
| `ViewerIdentityResolver.kt` | Unified person/account identity & display-name resolution across linked media-server profiles |
| `src/main/kotlin/app/hononeko/miru/analytics/service` | `HistoryQueryService.kt` (paginated history & detail with transcode-cause/player/platform filters via read-only `HistoryReadRepository` + `AnalyticsQueryRepository`), `StatsOverviewService.kt` (overview KPIs, SQL-pushed heatmap, clients/codecs, transcode root causes, unified per-user stats), `TranscodeCausesAccumulator.kt`, `WrappedStatsService.kt` (Year in Review, highlights, patterns, timezone fallback), `WrappedPatternsService.kt` (persistent pattern snapshot lifecycle & nightly refresh), `PersonalHighlightsService.kt` (calendar-gated Timely Personal Highlights lifecycle & nightly refresh), `EnrichedMetadataLoader.kt` (direct + show-level + canonical media-graph enriched metadata loader for pattern detectors), `AnalyticsScopeSupport.kt`, `DailyStatsAggregator.kt`, `StatsAccumulators.kt`, `WrappedHighlightsCalculator.kt` |
| `src/main/kotlin/app/hononeko/miru/analytics/patterns` | `WrappedPatternModels.kt`, `WrappedPatternEngine.kt`, `SeasonalRitualDetectors.kt`, `MultiYearDetectors.kt`, `HabitAndEraDetectors.kt`, `MetadataDetectors.kt`, `MilestoneAndMoodDetectors.kt`, `CalendarHighlightWindow.kt`, `TimelyHighlightsEngine.kt` — surprise-scored, hemisphere-aware, metadata-enriched Personal Wrapped & calendar-gated Timely Personal Highlights engines |
| `src/main/kotlin/app/hononeko/miru/analytics/cache` | `StatsResultCache.kt`, `AnalyticsReadBulkhead.kt`, `AnalyticsQueryTelemetry.kt`, `StatsCacheInvalidatingRepositories.kt` — in-memory pre-serialized/pre-gzipped (`EncodedStatsPayload`) stats result cache with scoped invalidation (`invalidatePlayback`, `invalidateLibrary`, `invalidateLibraries`, `invalidateUser`, hard `invalidateAll`), bounded stale-while-revalidate (`STATS_CACHE_SWR_SECONDS`) singleflight background refresh for coarse queries (`365d`/`all`/`wrapped`/`storage-roi`) cancelled on `ApplicationStopping`, bounded concurrency bulkhead (`AnalyticsReadBulkhead`, shedding overflow uncached computes with HTTP `503` + `Retry-After` while cache hits & coalesced waiters bypass permits), bounded-label analytics read latency/slow-query telemetry (`AnalyticsQueryTelemetry`), and write-through repository decorators (`StatsInvalidatingPlaybackWriteRepository`, composite `StatsInvalidatingPlaybackHistoryRepository`, plus user/account/server/library decorators), served directly via `Accept-Encoding: gzip` negotiation (`respondCachedStats`); bypassed on followers (`isCacheActive = isLeader`) and hard-cleared on leadership handoff or account/RBAC/server/bulk-import mutations |
| `LibraryQueryService.kt` | Library sections, growth snapshots, per-section & cross-library recently added, global hygiene summary, per-section stale-media report, & cached cross-library/per-section Storage ROI (`ADMIN`) |
| `MediaDetailsService.kt` | Live upstream metadata + series/season context merged with RBAC-scoped play summaries |
| `StreamControlService.kt` | Manual stream termination, guardrail rule CRUD, termination audit log, emits `WebhookEvent.StreamTerminated` via `WebhookEmitter` |
| `StreamGuardrailEvaluator.kt`, `StreamGuardrailRunner.kt` | Stateful 4K transcode, paused timeout, and concurrent-stream policy evaluator + event/ticker runner (`DISABLED`/`WARN`/`ENFORCE`) |
| `WebhookService.kt` | Admin webhook target CRUD, test dispatch, delivery history |
| `TautulliCompatService.kt` | Tautulli-compatible `get_activity`, `get_users`, `get_server_info`, `get_home_stats` (incl. `top_users`), `get_history`, library summaries, watch-time & Plex hierarchy queries |
| `ReleaseCheckService.kt` | Leader-scheduled GitHub Releases SemVer check (`UPDATE_CHECK_ENABLED`, fail-open) persisted in `release_check_state` for non-blocking leader/follower reads |
| `MediaServerStatusService.kt`, `MediaServerOnboardingService.kt`, `MediaServerManagementService.kt`, `MediaUserSyncService.kt`, `MediaSectionAccessChecker.kt`, `PlexOAuthService.kt`, `JellyfinQuickConnectService.kt` | Covered in `media-servers-and-realtime.md` |

## Outbound Webhooks & Tautulli Importer

| Subsystem | Path | Key Files & Contracts |
|---|---|---|
| Outbound webhooks | `src/main/kotlin/app/hononeko/miru/webhook` | `WebhookModels.kt` (v1 payload), `WebhookEvent.kt` (`WebhookEmitter` + sealed `WebhookEvent` across playback, stream/bandwidth, guardrail, library, user, auth, server health/realtime & import triggers), `WebhookCooldownTracker.kt`, `WebhookRail.kt` (dedicated bounded rail, server-scope & threshold matching, lazy `WebhookContextResolver`, `WebhookTargetProvider`, `WebhookDeliverySink`), `SessionWebhookSource.kt`, `ServerHealthWebhookSource.kt`, `RealtimeConnectionWebhookSource.kt`, `WebhookSourceRunner.kt`, `WebhookDispatcher.kt` (async delivery, HMAC-SHA256 `X-Miru-Signature-256`, retries), `PinnedWebhookHttpPoster.kt` (DNS-pinned HTTP/HTTPS delivery with `Proxy.NO_PROXY`), `WebhookUrlSafety.kt`. Payload schema contract in `docs/webhooks.md` is verified by `WebhookRailTest.kt` |
| Importer core | `src/main/kotlin/app/hononeko/miru/importer/core` | `CanonicalImportModels.kt` (`CanonicalImportRecord` sealed `Manifest`/`User`/`Play` DTOs, zero persistence/analytics deps), `CanonicalImportNdjson.kt` (streaming `.ndjson`/`.ndjson.gz` codec & schema v1 validation), `CanonicalHistoryImportPort.kt` (inbound ACL port + `CanonicalImportKeyBuilder`), `MiruCanonicalHistoryImportPort.kt` (persistence-backed port & CLI factory), `ImportJobLifecycle.kt` (`ImportJobLifecycle`, `createPostImportInvalidator`), `ImportedUserWriter.kt`, `HistoryBatchImportSink.kt`, `ImportPlayNormalizer.kt` |
| Importers (Tautulli) | `src/main/kotlin/app/hononeko/miru/importer` | `TautulliCli.kt`, `TautulliDataSource.kt`, `TautulliSqliteReader.kt` (read-only streaming reader with SQLite magic-header check, `TempStore.FILE`, safe `immutable=1` URI on non-WAL snapshots), `TautulliImporterService.kt` (ACL translator emitting `CanonicalImportRecord` to `CanonicalHistoryImportPort` with zero persistence/analytics imports), `TautulliImportJobManager.kt`, `TautulliImportModels.kt` |
| Tracearr importer | `src/main/kotlin/app/hononeko/miru/importer/tracearr` | `TracearrDataSource.kt`, `TracearrPublicApiClient.kt` (Public API v2 Bearer client with envelope/version compatibility check, `MediaServerUrlSafety`, `ServerOriginGuard`, `Redirect.NEVER`, cursor paging, proactive pacing & `429 Retry-After` backoff), `TracearrImporterService.kt` (ACL translator emitting `CanonicalImportRecord` to `CanonicalHistoryImportPort` with zero persistence/analytics imports), `TracearrImportJobManager.kt`, `TracearrCli.kt`, `TracearrImportModels.kt` |

## Cross-Cutting HTTP Contracts

- **OpenAPI & compatibility:** `src/main/resources/openapi/openapi.yaml` is the source of truth for
  `/api/v1` (see `docs/compatibility.md`). Frontend types are generated from it (`cd web && bun run api:gen`).
- **SSE & compression:** `/api/v1/streams/events` sends initial `snapshot`, then shared pre-encoded
  `SessionEventFrames` (`session_started` / `session_updated` / `session_stopped`), scoped `ServerStatusFrames`
  (`server_status`), and keepalive `heartbeat` events. Excluded from Ktor gzip/deflate in `Application.kt`.
- **Follower guard:** `LeaderOnlyPlugin.kt` (`Route.leaderOnly`) returns `503 Service Unavailable` + `Retry-After` on SSE and leader-only mutating routes while standing by as a follower.
- **Centralized auth policies & fail-closed audit:** `Application.kt` installs `MiruAuthContext` once via `installMiruAuth(...)`, routes declare `publicApi` / `requireAuth` / `requireAdmin` / `requireApiKey` without threading `authService`/`authMode`, and `verifyApiRouteAuthPolicies(this)` asserts every leaf HTTP/SSE handler under `/api` and `/tautulli` has exactly one `RouteAuthPolicy`.
