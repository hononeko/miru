# Domain: Media Servers, Realtime Pipeline & Artwork

Scope: `adapter/` (`plex/`, `jellyfin/`), `session/`, `library/`, `artwork/`, and runtime
management/sync services. Adding a new server type: `flows/add-media-server-adapter.md`.

## Multi-Server Pipeline

```
PlexRuntimeManager    ──┐ (ManagedMediaServerRuntime: DelegatingMediaServerAdapter + SessionReconciler + SessionStateEngine)
                        ├─> MediaServerRegistry (merges sessionEvents & reconcileHealth; resolves adapterForServer)
JellyfinRuntimeManager ─┘     ├──> SessionEventFrames -> StreamsAndUsersRoutes (SSE /api/v1/streams/events)
                              ├──> StreamGuardrailRunner (4K / paused / concurrent caps)
                              ├──> WebhookSourceRunner -> WebhookRail (outbound webhooks)
                              └──> MiruMetricsService (live stream gauges & counters)
```

## Adapters & Runtimes (`src/main/kotlin/app/hononeko/miru/adapter/`)

| Component | Path | Responsibility & Contracts |
|---|---|---|
| Adapter contract | `src/main/kotlin/app/hononeko/miru/adapter/MediaServerAdapter.kt` | Upstream contract returning `Either<MiruError, T>` (health, active sessions, users, library access/sections/items via `LibraryItemType`, media details/children, artwork, terminate, WS events) |
| Shared adapter primitives | `src/main/kotlin/app/hononeko/miru/adapter/DelegatingMediaServerAdapter.kt`, `src/main/kotlin/app/hononeko/miru/adapter/RealtimeLifecycle.kt`, `src/main/kotlin/app/hononeko/miru/adapter/BackoffPolicy.kt`, `src/main/kotlin/app/hononeko/miru/adapter/CredentialSource.kt` | Provider-agnostic `DelegatingMediaServerAdapter`, `RealtimeLifecycle`, `ConnectionState` + `toRealtimeConnectionSignal`, exponential `BackoffPolicy`, and `CredentialSource` |
| Domain models & external URLs | `src/main/kotlin/app/hononeko/miru/adapter/MediaServerModels.kt`, `src/main/kotlin/app/hononeko/miru/adapter/MediaServerExternalUrl.kt`, `src/main/kotlin/app/hononeko/miru/adapter/MediaServerUrlSafety.kt`, `src/main/kotlin/app/hononeko/miru/adapter/PlayerPlatformNormalizer.kt` | Canonical server-agnostic DTOs (`ServerSummary`, `ReconcileHealthSignal`, `ActiveStreamSnapshot`, `StreamTechnicalInfo`, `MediaUser`, `LibrarySectionInfo`, `LibraryItemType`, `MediaItemDetails`, `MediaServerEvent`), optional external URL normalization/validation, onboarding SSRF URL validation, and generic/framework player platform-to-OS resolution |
| Multi-server registry | `src/main/kotlin/app/hononeko/miru/adapter/MediaServerRegistry.kt` | `ManagedMediaServerRuntime` contract + `MediaServerRegistry` (merges flows, maps `serverId -> MediaServerAdapter`, env-managed detection, public/admin status views) |
| Plex adapter & runtime | `src/main/kotlin/app/hononeko/miru/adapter/plex` | `PlexMediaServerAdapter`, `PlexRuntimeManager` (env or encrypted DB token), `PlexNotificationListener`/`Parser`/`Dtos`, `PlexMapper`/`Dtos`, `PlexTvUsersXmlParser`, `PlexTvSharedServersXmlParser`, `PlexRealtime` |
| Plex OAuth | `src/main/kotlin/app/hononeko/miru/adapter/plex/PlexOAuthService.kt` | PIN flow against `plex.tv` via `PlexOAuthClient.kt`; encrypts selected token with `CredentialCrypto` and hot-reloads `PlexRuntimeManager` |
| Jellyfin adapter & runtime | `src/main/kotlin/app/hononeko/miru/adapter/jellyfin` | `JellyfinMediaServerAdapter`, `JellyfinRuntimeManager` (env or encrypted DB API key), `JellyfinNotificationListener`/`Parser`, `JellyfinMapper`/`Dtos` |
| Jellyfin Quick Connect | `src/main/kotlin/app/hononeko/miru/adapter/jellyfin/JellyfinQuickConnectService.kt` | Quick Connect onboarding via `JellyfinQuickConnectClient.kt`; persists encrypted API key and hot-reloads `JellyfinRuntimeManager` |
| Disconnect & remove | `src/main/kotlin/app/hononeko/miru/service/MediaServerManagementService.kt` | Disconnects UI-configured servers (stops runtime, closes active sessions into history, revokes Jellyfin API key, keeps history) or permanently deletes disconnected records |

## Session State, Library Sync, User Sync & Artwork

| Component | Path | Responsibility & Contracts |
|---|---|---|
| Session events | `src/main/kotlin/app/hononeko/miru/session/SessionEvents.kt` | `SessionEvent` (`SessionStarted`, `SessionUpdated`, `SessionStopped`) + `StopReason` (`EXPLICIT_STOP`, `VANISHED`, `CRASH_RECOVERY`) |
| Session reconciler | `src/main/kotlin/app/hononeko/miru/session/SessionReconciler.kt` | Combines WS events (debounced) with periodic polling fallback; emits `ReconcileHealthSignal` |
| Session state engine | `src/main/kotlin/app/hononeko/miru/session/SessionStateEngine.kt` | Tracks `active_sessions`, enforces `minPlayDurationSeconds`, `resumeMergeWindowSeconds`, `watchedThresholdPercent`, missed-poll finalization, and crash recovery; writes `playback_history` |
| Live sessions read-through | `src/main/kotlin/app/hononeko/miru/session/LiveActiveSessionRepository.kt` | Serves `active_sessions` `findAll()` from session engines' memory (plus version-checked startup/unmanaged DB fallback) while delegating writes to `ActiveSessionRepository`; bypasses in-memory cache on followers (`isCacheActive = isLeader`) and clears on leadership handoff |
| Library collector | `src/main/kotlin/app/hononeko/miru/library` | `LibraryStatsCollector.kt` + `LibraryModels.kt`: periodic fast/deep scans, WS timeline-triggered refresh, `library_snapshots`, `media_items_cache` enriched metadata (`genres`/`directors`/`cast`/`studio`) & scheduled `library_metadata_enrich` backfill, item pruning, `user_library_access` sync. Composite trigger wired in `Application.kt` |
| User sync | `src/main/kotlin/app/hononeko/miru/service/MediaUserSyncService.kt` | Periodically syncs upstream users per configured runtime, marks users who lost server access deactivated while keeping history, and invokes `EmailMediaUserLinker.relinkAll()` |
| Section access guard | `src/main/kotlin/app/hononeko/miru/service/MediaSectionAccessChecker.kt` | Fail-closed LRU-cached library-section RBAC check for non-admin direct metadata/artwork lookups |
| Artwork proxy | `src/main/kotlin/app/hononeko/miru/artwork` | `ArtworkProxyService.kt` (proxies media thumb/art + user avatars without leaking upstream tokens), `AvatarImageValidator.kt` (magic-byte PNG/JPEG/WebP + size checks for uploaded/imported avatars), `BoundedArtworkCache.kt` (in-memory LRU byte-bounded cache), `IpAddressSafety.kt` & `PinnedHttpsAvatarFetcher.kt` (DNS-pinned SSRF protection + allowlisted avatar hosts) |

## Testing Harnesses

- `src/test/kotlin/app/hononeko/miru/adapter/MediaServerAdapterContractSpec.kt` + `MediaServerAdapterContractTest.kt`:
  shared contract test suite exercising both Plex and Jellyfin adapters against mock HTTP engines.
- `src/test/kotlin/app/hononeko/miru/adapter/EmbeddedMediaTestServers.kt`: embedded mock servers for
  end-to-end Kotlin pipeline tests (`MediaServerPipelineIntegrationTest.kt`, `MediaServerRegistryAndMultiServerTest.kt`).
