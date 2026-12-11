# Domain: Media Servers, Realtime Pipeline & Artwork

Scope: `adapter/` (`plex/`, `jellyfin/`), `session/`, `library/`, `artwork/`, and runtime
management/sync services. Adding a new server type: `flows/add-media-server-adapter.md`.

## Multi-Server Pipeline

```
ServerInstanceRuntime (Plex)     ──┐ (ManagedMediaServerRuntime: MediaServerProvider + DelegatingMediaServerAdapter + SessionReconciler + SessionStateEngine + sync workers)
                                   ├─> MediaServerRegistry (merges sessionEvents & reconcileHealth; ServerAdapterResolver; LibrarySyncTrigger)
ServerInstanceRuntime (Jellyfin) ──┘     ├──> SessionEventFrames & ServerStatusFrames (via MediaServerStatusService -> SSE /api/v1/streams/events)
                                         ├──> StreamGuardrailRunner (4K / paused / concurrent caps)
                                         ├──> WebhookSourceRunner -> WebhookRail (outbound webhooks)
                                         └──> MiruMetricsService (live stream gauges & counters)
```

## Adapters & Runtimes (`miru-core/src/main/kotlin/app/hononeko/miru/adapter`, `miru-app/src/main/kotlin/app/hononeko/miru/adapter`)

| Component | Path | Responsibility & Contracts |
|---|---|---|
| Adapter contract | `miru-core/src/main/kotlin/app/hononeko/miru/adapter/MediaServerAdapter.kt` | Upstream contract returning `Either<MiruError, T>` (health, active sessions, users, library access/sections/items via `LibraryItemType`, media details/children, artwork, terminate, WS events) |
| Shared adapter primitives | `miru-core/src/main/kotlin/app/hononeko/miru/adapter/DelegatingMediaServerAdapter.kt`, `miru-core/src/main/kotlin/app/hononeko/miru/adapter/RealtimeLifecycle.kt`, `miru-core/src/main/kotlin/app/hononeko/miru/adapter/BackoffPolicy.kt`, `miru-core/src/main/kotlin/app/hononeko/miru/adapter/CredentialSource.kt` | Provider-agnostic `DelegatingMediaServerAdapter`, `RealtimeLifecycle`, `ConnectionState` + `toRealtimeConnectionSignal`, exponential `BackoffPolicy`, and `CredentialSource` |
| Provider plugin & resolver ports | `miru-core/src/main/kotlin/app/hononeko/miru/adapter/MediaServerProvider.kt`, `miru-core/src/main/kotlin/app/hononeko/miru/adapter/ServerAdapterResolver.kt` | Pure `MediaServerProvider` + `MediaServerCapabilities` + `MediaServerProviderCatalog` + `MediaServerNotificationSource` + `SecretDecryptor` plugin contract (with `sortOrder` and `buildMediaItemUrl`) and `ServerAdapterResolver` port (zero Ktor/Exposed/runtime coupling) |
| Shared HTTP engine & origin guard | `miru-app/src/main/kotlin/app/hononeko/miru/adapter/http/SharedMediaServerHttpEngine.kt`, `miru-app/src/main/kotlin/app/hononeko/miru/adapter/http/ServerOriginGuard.kt` | Process-shared hardened Ktor `Java` `HttpClientEngine` (`Redirect.NEVER`, no `CookieHandler`, closed only on app shutdown) + fail-closed `ServerOriginGuard` Ktor client plugin & `ServerOrigin` pinning (per-server origin + narrow Plex `plex.tv` allowlist, `Cookie` header stripping, pre-credential origin checks for REST & WS) |
| Domain models & external URLs | `miru-core/src/main/kotlin/app/hononeko/miru/adapter/MediaServerModels.kt`, `miru-core/src/main/kotlin/app/hononeko/miru/adapter/MediaServerExternalUrl.kt`, `miru-core/src/main/kotlin/app/hononeko/miru/adapter/MediaServerUrlSafety.kt` | Canonical server-agnostic DTOs (`ServerSummary`, `ReconcileHealthSignal`, `ActiveStreamSnapshot`, `StreamTechnicalInfo`, `MediaUser`, `LibrarySectionInfo`, `LibraryItemType`, `MediaItemDetails`, `MediaServerEvent`), optional external URL normalization/validation, and onboarding SSRF URL validation (pure GUID & platform normalizers live in `domain/`) |
| Multi-server runtime & registry | `miru-core/src/main/kotlin/app/hononeko/miru/adapter/runtime/ServerInstanceRuntime.kt`, `miru-core/src/main/kotlin/app/hononeko/miru/adapter/runtime/MediaServerRegistry.kt`, `miru-app/src/main/kotlin/app/hononeko/miru/adapter/runtime/ServerInstanceRuntimeFactory.kt` | Unified `ServerInstanceRuntime` (owning adapter/WS/reconciler/sessionEngine/sync workers, wired via `ServerInstanceRuntimeFactory` in `:miru-app`), `ManagedMediaServerRuntime` contract, and dynamic `MediaServerRegistry` (`ConcurrentHashMap` runtime supervisor supporting concurrent multi-instance Plex & Jellyfin runtimes from `MEDIA_SERVER_<KEY>_*` and encrypted DB records, hot-activate/disconnect, HA step-down reset, merged flows, `ServerAdapterResolver` & `LibrarySyncTrigger`, env-managed detection; zero `http/`/`auth/` imports) |
| Plex provider & adapter | `miru-app/src/main/kotlin/app/hononeko/miru/adapter/plex` | `PlexMediaServerProvider`, `PlexMediaServerAdapter`, `PlexNotificationListener`/`Parser`/`Dtos`, `PlexMapper`/`Dtos`, `PlexOAuthClient`, `PlexTvUsersXmlParser`, `PlexTvSharedServersXmlParser` |
| Plex OAuth | `miru-core/src/main/kotlin/app/hononeko/miru/service/PlexOAuthService.kt` | PIN flow against `plex.tv` via `PlexOAuthClient.kt`; encrypts selected token with `CredentialCrypto` and hot-reloads `ServerInstanceRuntime` |
| Jellyfin provider & adapter | `miru-app/src/main/kotlin/app/hononeko/miru/adapter/jellyfin` | `JellyfinMediaServerProvider`, `JellyfinMediaServerAdapter`, `JellyfinNotificationListener`/`Parser`, `JellyfinQuickConnectClient`, `JellyfinMapper`/`Dtos` |
| Jellyfin Quick Connect | `miru-core/src/main/kotlin/app/hononeko/miru/service/JellyfinQuickConnectService.kt` | Quick Connect onboarding via `JellyfinQuickConnectClient.kt`; persists encrypted API key and hot-reloads `ServerInstanceRuntime` |
| Silo provider & adapter | `miru-app/src/main/kotlin/app/hononeko/miru/adapter/silo` | `SiloMediaServerProvider`, `SiloMediaServerAdapter`, `SiloNotificationListener`/`Parser`, `SiloMapper`/`Dtos`/`Config` targeting native `/api/v2` + ticket-authenticated `/api/v2/events/ws` (`sessions`, `catalog`) |
| Server status, onboarding & management | `miru-core/src/main/kotlin/app/hononeko/miru/service/MediaServerStatusService.kt`, `miru-core/src/main/kotlin/app/hononeko/miru/service/MediaServerOnboardingService.kt`, `miru-core/src/main/kotlin/app/hononeko/miru/service/MediaServerManagementService.kt` | Projects public/admin server status DTOs (including `maxServers`, `activeCount`, `envManaged`, `envKey`, `pollIntervalSeconds`) from `MediaServerRegistry`, coordinates manual/OAuth/Quick Connect onboarding (`MIRU_MAX_MEDIA_SERVERS` cap + strict env-managed `409 Conflict` guard + dynamic `activateStoredServer`), and handles disconnect/update/removal with strict GitOps `409 Conflict` on env-managed servers |

## Session State, Library Sync, User Sync & Artwork

| Component | Path | Responsibility & Contracts |
|---|---|---|
| Session events | `miru-core/src/main/kotlin/app/hononeko/miru/session/SessionEvents.kt` | `SessionEvent` (`SessionStarted`, `SessionUpdated`, `SessionStopped`) + `StopReason` (`EXPLICIT_STOP`, `VANISHED`, `CRASH_RECOVERY`) |
| Session reconciler | `miru-core/src/main/kotlin/app/hononeko/miru/session/SessionReconciler.kt` | Combines WS events (debounced) with periodic polling fallback; emits `ReconcileHealthSignal` |
| Session state engine | `miru-core/src/main/kotlin/app/hononeko/miru/session/SessionStateEngine.kt` | Tracks `active_sessions`, enforces `minPlayDurationSeconds`, `resumeMergeWindowSeconds`, `watchedThresholdPercent`, missed-poll finalization, and crash recovery; writes `playback_history` |
| Live sessions read-through | `miru-core/src/main/kotlin/app/hononeko/miru/session/LiveActiveSessionRepository.kt` | Serves `active_sessions` `findAll()` from session engines' memory (plus version-checked startup/unmanaged DB fallback) while delegating writes to `ActiveSessionRepository`; bypasses in-memory cache on followers (`isCacheActive = isLeader`) and clears on leadership handoff |
| Library collector | `miru-core/src/main/kotlin/app/hononeko/miru/library` | `LibraryStatsCollector.kt` + `LibraryModels.kt`: periodic fast/deep scans, WS timeline-triggered refresh, `library_snapshots`, `media_items_cache` enriched metadata (`genres`/`directors`/`cast`/`studio`) & scheduled `library_metadata_enrich` backfill, item pruning, `user_library_access` sync. Composite trigger wired in `Application.kt` |
| User sync | `miru-core/src/main/kotlin/app/hononeko/miru/service/MediaUserSyncService.kt` | Periodically syncs upstream users per configured runtime, marks users who lost server access deactivated while keeping history, and invokes `EmailMediaUserLinker.relinkAll()` |
| Section access guard | `miru-core/src/main/kotlin/app/hononeko/miru/service/MediaSectionAccessChecker.kt` | Fail-closed LRU-cached library-section RBAC check for non-admin direct metadata/artwork lookups |
| Artwork proxy | `miru-core/src/main/kotlin/app/hononeko/miru/artwork`, `miru-app/src/main/kotlin/app/hononeko/miru/artwork` | `ArtworkProxyPort.kt` (`ArtworkProxy`, `ArtworkKind` in `:miru-core`), `ArtworkProxyService.kt` (proxies media thumb/art + user avatars without leaking upstream tokens, snapping `w`/`h` to canonical dimension buckets before caching/singleflight/transcoding and negotiating WebP/JPEG via local `ImageTranscoder` or upstream adapter hints), `ImageTranscoder.kt` & `NativeImageTranscoder.kt` (Java 25 FFM binding to `native/miru-img` Rust `libmiru_img.so` with bounded `Semaphore` concurrency, EXIF rotation, pixel-bomb limits, WebP/JPEG encoding & `NoOpImageTranscoder` fallback), `AvatarImageValidator.kt` (magic-byte PNG/JPEG/WebP + size checks for uploaded/imported avatars), `ArtworkCacheStore.kt`, `BoundedArtworkCache.kt` (L1 in-memory LRU byte-bounded cache + short-TTL negative 404 cache), `DiskArtworkCache.kt` (L2 sharded atomic on-disk LRU cache with `tmpfs` guard & async eviction unlink), `TieredArtworkCache.kt` (L1+L2 coordinator & Prometheus lookup telemetry), `IpAddressSafety.kt` & `PinnedHttpsAvatarFetcher.kt` (DNS-pinned SSRF protection + allowlisted avatar hosts) |

## Testing Harnesses

- `miru-app/src/test/kotlin/app/hononeko/miru/adapter/MediaServerAdapterContractSpec.kt` + `MediaServerAdapterContractTest.kt`:
  capability-aware shared contract test suite exercising Plex, Jellyfin, Silo, and capability-restricted adapters against mock HTTP engines.
- `miru-app/src/test/kotlin/app/hononeko/miru/adapter/EmbeddedMediaTestServers.kt`: embedded mock servers for
  end-to-end Kotlin pipeline tests (`MediaServerPipelineIntegrationTest.kt`, `MediaServerRegistryAndMultiServerTest.kt`).
