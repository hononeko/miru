# Domain: Core, Configuration, Errors & Telemetry

Scope: application entrypoint, dependency wiring, typed config loading, `MiruError` hierarchy,
health probes, structured JSON logging, and Prometheus metrics. Auth: `auth-and-security.md`.
HTTP routes: `http-api-and-services.md`.

## Entrypoint & Wiring

```
main() (Application.kt)
  ├── args[0] == "import" -> ImportCli.run() (ImportCli.kt -> TautulliCli / TracearrCli)
  ├── args[0] == "backup" -> BackupCli.run() (BackupCli.kt -> offline MIRUENC1 decrypt)
  └── runServer()
        ├── loadStartupConfig()         -> AppConfigLoader.load(env, application.conf)
        ├── initDatabase()              -> DatabaseFactory.createAndMigrate()
        ├── createPersistenceRuntime()  -> PersistenceRuntime (DB, TX runner, CQRS write/read repos, caches)
        ├── createAuthRuntime()         -> AuthRuntime (AuthService, OIDC, AuthRateLimiter, shared AdminProbeRateLimiter, SessionCleanupService)
        ├── createAnalyticsRuntime()    -> AnalyticsRuntime (StatsResultCache, History/Stats/Wrapped/Highlights)
        ├── createCoreRuntime()         -> CoreRuntime (MediaServerRegistry, guardrails, webhooks, artwork, metrics)
        ├── createImportRuntime()       -> ImportRuntime (CanonicalHistoryImportPort, Tautulli & Tracearr jobs)
        ├── createIntegrationRuntime()  -> IntegrationRuntime (ExternalIntegrationService, ExternalIntegrationModule registry)
        └── embeddedServer(Netty)       -> registerLifecycleHandlers(bundles) + miruModule()
```

## Components

| Area | Path | Responsibility & Contracts |
|---|---|---|
| Entrypoint & DI | `miru-app/src/main/kotlin/app/hononeko/miru/Application.kt`, `miru-app/src/main/kotlin/app/hononeko/miru/ServiceFactories.kt`, `miru-app/src/main/kotlin/app/hononeko/miru/ImportCli.kt`, `miru-app/src/main/kotlin/app/hononeko/miru/BackupCli.kt`, `miru-app/src/main/kotlin/app/hononeko/miru/ShutdownCoordinator.kt` | `MiruJson` (`ignoreUnknownKeys`, `encodeDefaults`, `explicitNulls = false`), `miruModule(...)`, bundle-driven `registerLifecycleHandlers` & `cleanupOnStartupFailure`, bounded parallel `stopAllWithBudget` + `ensureSseShutdownJob`, `LazyCloseableHttpClient`, `SharedMediaServerHttpEngine` lifecycle, `resolveAppVersion()`; `ServiceFactories.kt` delegates to `runtime/` bundles; `ImportCli.kt` routes `miru import <tautulli\|tracearr>`; `BackupCli.kt` routes `miru backup decrypt` |
| Runtime bundles | `miru-app/src/main/kotlin/app/hononeko/miru/runtime` | `RuntimeLifecycle.kt` (`RuntimeBundle`, `CacheInvalidatable`, `LeaderManagedLifecycle`), `PersistenceRuntime.kt`, `AuthRuntime.kt`, `AnalyticsRuntime.kt`, `CoreRuntime.kt`, `ImportRuntime.kt`, `IntegrationRuntime.kt`, `ExternalIntegrationModule.kt`, `SeerrIntegrationModule.kt` — per-domain runtime composition bundles with uniform cache invalidation, leader-gated start/stop, scope drain, pluggable integration modules, and ordered resource teardown |
| Config loader | `miru-core/src/main/kotlin/app/hononeko/miru/config/AppConfig.kt`, `miru-core/src/main/kotlin/app/hononeko/miru/config/AppConfigModels.kt`, `miru-core/src/main/kotlin/app/hononeko/miru/config/AppConfigValidators.kt`, `miru-core/src/main/kotlin/app/hononeko/miru/config/AppConfigPathResolvers.kt`, `miru-core/src/main/kotlin/app/hononeko/miru/config/AppConfigLoader.kt`, `miru-core/src/main/kotlin/app/hononeko/miru/config/LegacyAdapterConfigs.kt`, `miru-core/src/main/kotlin/app/hononeko/miru/config/ConfigSource.kt`, `miru-core/src/main/kotlin/app/hononeko/miru/config/MediaServersConfig.kt` | Framework-agnostic `ConfigSource` (zero Ktor deps, built-in `application.conf` HOCON parser preserving URL `//` schemes) + decomposed `AppConfig` models, validators, path resolvers, and `AppConfigLoader` (`Either<MiruError.ValidationError, AppConfig>`) + `MediaServersConfig` (`MEDIA_SERVER_<KEY>_*` keyed multi-server parser & removed 1.x env var guards) + `LegacyAdapterConfigs` (`PlexConfig`/`JellyfinConfig`) + `TautulliImportConfig` / `resolveTautulliImportStagingDir` + `ArtworkCacheConfig` (`MIRU_IMAGE_LIB_PATH` -> `NativeImageTranscoder` & non-`tmpfs` auto-resolution). Precedence: env var > HOCON (`application.conf`) > default. Secrets redacted in `toString()` |
| Config defaults | `miru-app/src/main/resources/application.conf` | Commented HOCON override reference (`miru.*`) mirroring Kotlin defaults in `AppConfigModels.kt` without active duplicate assignments |
| Leader election | `miru-core/src/main/kotlin/app/hononeko/miru/leadership`, `miru-persistence/src/main/kotlin/app/hononeko/miru/leadership`, `miru-app/src/main/kotlin/app/hononeko/miru/leadership` | `LeadershipState`/`LeaderLock` (`:miru-core`), `PostgresAdvisoryLeaderLock` (dedicated JDBC connection in `:miru-persistence`), `LeaderElectionCoordinator` (serialized acquire/step-down; stops workers before releasing lock in `:miru-app`) |
| Scheduler | `miru-core/src/main/kotlin/app/hononeko/miru/scheduler`, `miru-app/src/main/kotlin/app/hononeko/miru/scheduler` | `CronExpression` (5-field UTC cron parser), `ScheduledJobService` (leader-gated `RealtimeLifecycle` coroutine scheduler with per-job `Mutex`, configurable `runOnStartup` `STARTUP` runs, and persistent run history), `ServerSyncRunners`, `BuiltInScheduledJobs` (`session_cleanup`, `library_deep_scan`, `library_metadata_enrich`, `library_access_sync`, `library_hygiene_alerts` [disabled by default], `user_sync`, `wrapped_patterns_refresh`, `personal_highlights_refresh`, `stats_rollup_maintenance`, `database_backup` (on file-backed SQLite), `release_update_check` when `UPDATE_CHECK_ENABLED=true`, `version_telemetry` when `TELEMETRY_ENABLED=true` and `DO_NOT_TRACK` is not set, and `seerr_requests_sync` when `ENABLE_SEERR_INTEGRATION=true`) |
| Domain primitives & errors | `miru-core/src/main/kotlin/app/hononeko/miru/domain`, `miru-core/src/main/kotlin/app/hononeko/miru/domain/error/MiruError.kt` | Pure framework-free domain primitives & classifiers (`BoundedTtlCache`, `IsoTimestampParser`, `TenantScope`, `MiruJson.kt`, `MediaArtworkUrl.kt`, `MediaPlaybackSemantics`, `TranscodeCauseClassifier`, `StreamDecisionClassifier`, `MediaCodecNormalizer`, `MediaProviderGuid` & `foldTitleForGraph`, `PlayerPlatformNormalizer`, `PlaybackNormalizers`, `UrlRedactor`, `OutboundUrlSafety` / `OutboundIpPolicy`) and sealed `MiruError` (`ValidationError`, `Unauthorized`, `Forbidden`, `NotFound`, `Conflict`, `TooManyRequests`, `ServiceUnavailable`, `UpstreamAuthError`, `UpstreamUnavailable`, `PersistenceError`, `InternalError`) |
| Error mapper | `miru-api/src/main/kotlin/app/hononeko/miru/http/ProblemDetails.kt` | Maps `MiruError` -> HTTP status + RFC 7807 `application/problem+json` (`https://miru.hononeko.app/errors/*`), sets `Retry-After` on 429/503, logs path only (never query) |
| Readiness probes | `miru-core/src/main/kotlin/app/hononeko/miru/health/ReadinessCheck.kt` | `ReadinessCheck` fun interface + `ReadinessService` (evaluates named checks concurrently for `/readyz`; DB check in `persistence/DatabaseReadinessCheck.kt`, passing probes logged at debug) |
| JSON logging | `miru-app/src/main/kotlin/app/hononeko/miru/logging/MiruJsonLogEncoder.kt`, `miru-core/src/main/kotlin/app/hononeko/miru/logging/LogField.kt` | Zero-dependency Logback NDJSON encoder + Logback-free `LogField` / `kv(key, value)` helper for top-level JSON log fields. Wired in `miru-app/src/main/resources/logback.xml` |
| Prometheus metrics | `miru-app/src/main/kotlin/app/hononeko/miru/metrics/MiruMetricsService.kt` | Bounded-cardinality Micrometer `PrometheusMeterRegistry` gauges/counters/histograms (`miru_active_streams`, bandwidth, library items/size, WS status, artwork cache, split core-write/reconcile/DB-contention/rollup latency & drift, analytics-read latency, and stats cache utilization/SWR/eviction/invalidation metrics). Served via `http/MetricsRoutes.kt` |
| Grafana dashboard | `docs/grafana/miru-dashboard.json` | Canonical dashboard JSON; mirrored verbatim in `charts/miru/files/miru-dashboard.json` |

## Background Lifecycle Contract

All workers stop with a bounded timeout on `ApplicationStopping` and cancel their `SupervisorJob`
scopes (with HTTP clients + DB closed on `ApplicationStopped` or in `cleanupOnStartupFailure`):

- **Always-on (`ApplicationStarted`/`ApplicationStopping`):** HTTP server, `/healthz`/`/readyz`, and `MiruMetricsService`.
- **Leader-gated** (started on `ApplicationStarted` when `LEADER_ELECTION_ENABLED=false`, or managed by `LeaderElectionCoordinator` acquire/loss callbacks on PostgreSQL when `true`): `MediaServerRegistry` (merges `sessionEvents` + `reconcileHealth`, runs `ServerInstanceRuntime` instances owning each server's `LibraryStatsCollector` + `MediaUserSyncService` + post-reload sync), `StreamGuardrailRunner`, `WebhookSourceRunner`, `WebhookRail`, `WebhookDispatcher`, `SessionCleanupService`, `ScheduledJobService`, and `TautulliImportJobManager`.
- **Leadership transitions:** `Application.kt` resets/cancels SSE streams and iterates uniformly over `RuntimeBundle` hooks (`invalidateRuntimeCaches`, `startLeaderManagedLifecycles`, `buildLeaderManagedShutdownTasks`), stopping leader workers before releasing the PostgreSQL advisory lock.

## Metrics Listener Contract

- Disabled by default (`METRICS_ENABLED=false`).
- When `METRICS_PORT != MIRU_PORT` (default separate port), `createDedicatedMetricsServer` binds a
  second Netty server serving only `/metrics`. When ports match, `metricsRoutes` mounts on the main app.
- `miru-app/src/test/kotlin/app/hononeko/miru/metrics/MiruMetricsServiceTest.kt` enforces byte-level JSON
  parity between `docs/grafana/miru-dashboard.json` and `charts/miru/files/miru-dashboard.json`
  and checks every `miru_*` metric referenced in the dashboard exists.

## Where to Change What

| Change | Files |
|---|---|
| Add or rename an env var / config option | `miru-core/src/main/kotlin/app/hononeko/miru/config/AppConfigModels.kt`, `miru-core/src/main/kotlin/app/hononeko/miru/config/AppConfigLoader.kt`, `miru-core/src/main/kotlin/app/hononeko/miru/config/MediaServersConfig.kt`, `miru-app/src/main/resources/application.conf`, `docs/environment-variables.md`, `.env.example`, `charts/miru/values.yaml` (+ `configmap.yaml`/`secret.yaml`/`values.schema.json`) |
| Add a new `MiruError` variant | `miru-core/src/main/kotlin/app/hononeko/miru/domain/error/MiruError.kt`, `miru-api/src/main/kotlin/app/hononeko/miru/http/ProblemDetails.kt`, `miru-api/src/test/kotlin/app/hononeko/miru/http/ProblemDetailsTest.kt`, `miru-app/src/test/kotlin/app/hononeko/miru/http/ErrorMappingTest.kt` |
| Add a Prometheus metric or dashboard panel | `miru-app/src/main/kotlin/app/hononeko/miru/metrics/MiruMetricsService.kt`, `docs/grafana/miru-dashboard.json`, `charts/miru/files/miru-dashboard.json` |
| Wire a new service or background worker | `miru-app/src/main/kotlin/app/hononeko/miru/runtime` (`PersistenceRuntime`, `AuthRuntime`, `AnalyticsRuntime`, `CoreRuntime`, `ImportRuntime`, `IntegrationRuntime`), `miru-app/src/main/kotlin/app/hononeko/miru/Application.kt`, `miru-app/src/main/kotlin/app/hononeko/miru/ServiceFactories.kt` |
