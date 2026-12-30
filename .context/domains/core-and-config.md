# Domain: Core, Configuration, Errors & Telemetry

Scope: application entrypoint, dependency wiring, typed config loading, `MiruError` hierarchy,
health probes, structured JSON logging, and Prometheus metrics. Auth: `auth-and-security.md`.
HTTP routes: `http-api-and-services.md`.

## Gradle Module DAG (Hexagonal Boundaries)

```text
:miru-core            (pure domain, ports, config, models, identity/access contracts — zero Ktor/Exposed/BouncyCastle deps)
  ├── :miru-runtime     (adapter.runtime, session engine, library.collector, scheduler.engine, webhook.engine, user sync)
  ├── :miru-services    (feature services, WebPush crypto/dispatcher, backup crypto/S3 support; depends on :miru-core, :miru-runtime)
  ├── :miru-auth        (auth services, Argon2id, OIDC domain)
  ├── :miru-analytics   (analytics services, patterns, stats cache)
  ├── :miru-persistence (Exposed tables/repos, Flyway, SQLite/PostgreSQL)
  ├── :miru-adapters    (Plex/Jellyfin/Silo/Subsonic/Navidrome/Dispatcharr Ktor adapters)
  ├── :miru-importers   (depends on :miru-core, :miru-adapters)
  ├── :miru-api         (Ktor routes/DTOs/auth middleware; depends on :miru-core, :miru-runtime, :miru-services, :miru-auth, :miru-analytics)
  └── :miru-app         (composition root, Ktor server, native artwork/S3/webhook delivery; depends on all)
```

## Entrypoint & Wiring

```
main() (Application.kt)
  ├── args[0] == "import" -> ImportCli.run() (ImportCli.kt -> importer/cli/{TautulliCli,TracearrCli,ServerHistoryCli,ReconcileCli})
  ├── args[0] == "backup" -> BackupCli.run() (BackupCli.kt -> offline MIRUENC1 decrypt)
  └── runServer() (returns Either<MiruError, Unit>; only main()/*Cli call exitProcess)
        ├── loadStartupConfig()              -> AppConfigLoader.load(env, application.conf)
        ├── MiruMetricsTelemetry()           -> registry + synchronous telemetry/metrics listeners
        ├── initDatabase()                   -> DatabaseFactory.createAndMigrate(..., telemetryListener)
        ├── createPersistenceRuntime()       -> PersistenceRuntime (DB, TX runner, ALL Exposed/caching repos)
        ├── createMediaServerInfrastructure()-> MediaServerInfrastructure (RuntimeBundle: HTTP engine, QC client, MediaServerRegistry, LiveActiveSessionRepository, MediaSectionAccessChecker)
        ├── createPlatformRuntime()          -> PlatformRuntime (RuntimeBundle: TieredArtworkCache, ArtworkProxyService, WebhookServicesBundle)
        ├── createAnalyticsRuntime()         -> AnalyticsRuntime (StatsResultCache, History/Stats/Wrapped/Highlights)
        ├── createIntegrationRuntime()       -> IntegrationRuntime (ExternalIntegrationService, ExternalIntegrationModule registry)
        ├── createAuthRuntime()              -> AuthRuntime (split :miru-auth services, own profileImportScope, OIDC, AuthRateLimiter, shared AdminProbeRateLimiter, SessionCleanupService)
        ├── createCoreRuntime()              -> CoreRuntime (guardrails, backups, scheduler, web push, metrics; zero CoreRuntimeOverrides)
        ├── createImportRuntime()            -> ImportRuntime (CanonicalHistoryImportPort, Tautulli, Tracearr, Server & Reconcile jobs)
        └── embeddedServer(Netty)            -> registerLifecycleHandlers(LIFO bundles) + miruModule(config, 6 route bundles)
```

## Components

| Area | Path | Responsibility & Contracts |
|---|---|---|
| Entrypoint & DI | `miru-app/src/main/kotlin/app/hononeko/miru/Application.kt`, `ServiceFactories.kt`, `ImportCli.kt`, `BackupCli.kt`, `ShutdownCoordinator.kt` | `MiruJson` (`ignoreUnknownKeys`, `encodeDefaults`, `explicitNulls = false`), `miruModule(...)` (`HttpServerOptions.manageRealtimeLifecycle`), LIFO `StartupCleanupStack`, bundle-driven `registerLifecycleHandlers` / `cleanupOnStartupFailure`, bounded parallel `stopAllWithBudget`, `ensureSseShutdownJob`, `LazyCloseableHttpClient`, `SharedMediaServerHttpEngine`, `resolveAppVersion()`; `ServiceFactories.kt` builds shared service groups; `ImportCli.kt` routes `miru import <tautulli\|tracearr>`; `BackupCli.kt` routes `miru backup decrypt` |
| Runtime bundles | `miru-app/src/main/kotlin/app/hononeko/miru/runtime` | Acyclic composition bundles (`RuntimeLifecycle.kt`, `PersistenceRuntime.kt`, `MediaServerInfrastructure.kt`, `PlatformRuntime.kt`, `AuthRuntime.kt`, `AnalyticsRuntime.kt`, `CoreRuntime.kt`, `InboundWebhookRuntimeComponents.kt`, `NotificationRuntimeWiring.kt`, `ImportRuntime.kt`, `IntegrationRuntime.kt`, `RouteDependencyBundles.kt`, `ServerInstanceRuntimeFactory.kt`, `ExternalIntegrationModule.kt`, `SeerrIntegrationModule.kt`, `CompositeCanonicalSourceRegistries.kt`): typed `miruModule(...)` route bundles (`AuthRouteDeps.from(authRuntime)`), `Either`-returning bootstrap, uniform cache invalidation, leader-gated start/stop, scope drain, and strict LIFO teardown |
| Config loader | `miru-core/src/main/kotlin/app/hononeko/miru/config` | `ConfigSource.kt` (zero-Ktor HOCON parser preserving URL `//`), `AppConfig.kt`, `AppConfigModels.kt`, `AppConfigValidators.kt`, `AppConfigPathResolvers.kt`, `IntegrationsConfigParser.kt`, `AppConfigLoader.kt` (`Either<MiruError.ValidationError, AppConfig>`), `MediaServersConfig.kt` (`MEDIA_SERVER_<KEY>_*` parser & removed 1.x guards), `TautulliImportConfig`, `ArtworkCacheConfig` (`MIRU_IMAGE_LIB_PATH` -> `NativeImageTranscoder` & non-`tmpfs` auto-resolution). Precedence: env var > `application.conf` > default; secrets redacted in `toString()` |
| Config defaults | `miru-app/src/main/resources/application.conf` | Commented HOCON override reference (`miru.*`) mirroring Kotlin defaults in `AppConfigModels.kt` without active duplicate assignments |
| Leader election | `miru-core/src/main/kotlin/app/hononeko/miru/leadership`, `miru-persistence/src/main/kotlin/app/hononeko/miru/persistence/leadership` | `LeadershipState`/`MutableLeadershipState`/`LeaderLock`/`LeaderElectionCoordinator` (`:miru-core`), `PostgresAdvisoryLeaderLock` (dedicated JDBC connection in `:miru-persistence`) |
| Scheduler | `miru-core/src/main/kotlin/app/hononeko/miru/scheduler`, `miru-runtime/src/main/kotlin/app/hononeko/miru/scheduler/engine`, `miru-app/src/main/kotlin/app/hononeko/miru/scheduler/builtin` | `CronExpression` (5-field UTC) & `ScheduledJobModels` (`:miru-core`), `ScheduledJobService` (leader-gated `RealtimeLifecycle`, per-job `Mutex`, `runOnStartup`, run history) & `ServerSyncRunners` (`:miru-runtime`), `BuiltInScheduledJobs` (`session_cleanup`, `library_deep_scan`, `library_metadata_enrich`, `library_access_sync`, `library_hygiene_alerts` [off by default], `user_sync`, `wrapped_patterns_refresh`, `personal_highlights_refresh`, `stats_rollup_maintenance`, `database_backup`, `release_update_check`, `version_telemetry`, `media_requests_sync`, `reported_issues_sync`) |
| Domain primitives & errors | `miru-core/src/main/kotlin/app/hononeko/miru/domain`, `miru-core/src/main/kotlin/app/hononeko/miru/domain/error` | Pure framework-free domain primitives & classifiers (`BoundedTtlCache`, `IsoTimestampParser`, `TenantScope`, `MiruJson.kt`, `MediaArtworkUrl.kt`, `MediaPlaybackSemantics`, `PlayRichness`, `TranscodeCauseClassifier`, `StreamDecisionClassifier`, `MediaCodecNormalizer`, `MediaProviderGuid` & `foldTitleForGraph`, `PlayerPlatformNormalizer`, `PlaybackNormalizers`, `UrlRedactor`, `OutboundUrlSafety` / `OutboundIpPolicy`), sealed `MiruError`, Ktor-free `ProblemDetails.kt` (`toProblemDetails`, `toHttpStatusCode`, `formatBinarySize`) |
| Notifications & Web Push | `miru-core/src/main/kotlin/app/hononeko/miru/notification`, `miru-services/src/main/kotlin/app/hononeko/miru/notification/engine`, `miru-app/src/main/kotlin/app/hononeko/miru/notification/delivery` | Ephemeral per-account `UserNotification` / `NotificationChannel` / `NotificationTopic` / `NotificationDeliveryMode` / `NotificationCatalog` / `NotificationDeliveryPolicyEvaluator` / `UserNotificationEmitter` / `UserNotificationBus` & `WebPushUrlSafety` (`:miru-core`), `PolicyEnforcingNotificationEmitter`, pure-JDK RFC 8291/8292 `WebPushCrypto` & `WebPushDispatcher` (`:miru-services`), and DNS-pinned `OkHttpWebPushHttpPoster` (`:miru-app`) |
| Error mapper | `miru-api/src/main/kotlin/app/hononeko/miru/http/ProblemDetails.kt` | Ktor transport adapter delegating to `domain/error/ProblemDetails.kt` (`application/problem+json`, `Retry-After` on 429/503, logs path only) |
| Readiness probes | `miru-core/src/main/kotlin/app/hononeko/miru/health/ReadinessCheck.kt` | `ReadinessCheck` fun interface + `ReadinessService` (evaluates named checks concurrently for `/readyz`; DB check in `persistence/DatabaseReadinessCheck.kt`, passing probes logged at debug) |
| JSON logging | `miru-app/src/main/kotlin/app/hononeko/miru/logging/MiruJsonLogEncoder.kt`, `miru-core/src/main/kotlin/app/hononeko/miru/domain/logging/LogField.kt` | Zero-dependency Logback NDJSON encoder + Logback-free `LogField` / `kv(key, value)` helper for top-level JSON log fields. Wired in `miru-app/src/main/resources/logback.xml` |
| Prometheus metrics | `miru-app/src/main/kotlin/app/hononeko/miru/metrics/MiruMetricsService.kt`, `MiruMetricsTelemetry.kt`, `MiruMetricsListeners.kt`, `MiruMetricNames.kt`, `MetricTagNormalizer.kt`, `LiveStreamMetricsBinder.kt`, `LibraryMetricsBinder.kt`, `CacheAndAnalyticsMetricsBinder.kt`, `DatabaseAndJobMetricsBinder.kt`, `SystemAndBackupMetricsBinder.kt` | Bounded-cardinality Micrometer `PrometheusMeterRegistry` gauges/counters/histograms coordinated by `MiruMetricsService` + `MiruMetricsTelemetry` across 5 domain meter binders backed by shared `MiruMetricNames` constants and `MetricTagNormalizer` tag normalizers. Served via `http/MetricsRoutes.kt` |
| Grafana dashboard | `docs/grafana/miru-dashboard.json` | Canonical dashboard JSON; mirrored verbatim in `charts/miru/files/miru-dashboard.json` |
| Shared contracts | `miru-core/src/main/kotlin/app/hononeko/miru/identity`, `miru-core/src/main/kotlin/app/hononeko/miru/access`, `miru-core/src/main/kotlin/app/hononeko/miru/domain/MediaResolution.kt` | `ViewerIdentityResolver` / `ViewerIdentityModels` (`identity`), `MediaSectionAccessChecker` (`access`), `is4kResolution` (`domain`), `ServerRefResolver` (`persistence/repository`), and `LibrarySyncTrigger` (`library`) shared cleanly across `:miru-core`, `:miru-runtime`, `:miru-services`, `:miru-auth`, and `:miru-analytics` |

## Background Lifecycle Contract

All workers stop with a bounded timeout on `ApplicationStopping` and cancel their `SupervisorJob`
scopes (with HTTP clients + DB closed on `ApplicationStopped` or in `cleanupOnStartupFailure`):

- **Always-on (`ApplicationStarted`/`ApplicationStopping`):** HTTP server, `/healthz`/`/readyz`, and `MiruMetricsService`.
- **Leader-gated** (started on `ApplicationStarted` when `LEADER_ELECTION_ENABLED=false`, or managed by `LeaderElectionCoordinator` acquire/loss callbacks on PostgreSQL when `true`): `MediaServerRegistry` (merges `sessionEvents` + `reconcileHealth`, runs `ServerInstanceRuntime` instances owning each server's `LibraryStatsCollector` + `MediaUserSyncService` + post-reload sync), `StreamGuardrailRunner`, `WebhookSourceRunner`, `WebhookRail`, `WebhookDispatcher`, `inbound-webhook-receiver` (`InboundTriggerCoordinator` + `PostgresTriggerRelayBus`), `SessionCleanupService`, `ScheduledJobService`, and `TautulliImportJobManager`.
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
| Wire a new service or background worker | `miru-app/src/main/kotlin/app/hononeko/miru/runtime` (`PersistenceRuntime`, `MediaServerInfrastructure`, `PlatformRuntime`, `AuthRuntime`, `AnalyticsRuntime`, `CoreRuntime`, `ImportRuntime`, `IntegrationRuntime`), `miru-app/src/main/kotlin/app/hononeko/miru/Application.kt`, `miru-app/src/main/kotlin/app/hononeko/miru/ServiceFactories.kt` |
