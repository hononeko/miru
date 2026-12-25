# Flow: Add or Extend a Media Server Adapter

Checklist for adding a new media server provider or extending Plex/Jellyfin/Silo capabilities.
Domain map: `domains/media-servers-and-realtime.md`. Reference implementations:
`miru-adapters/src/main/kotlin/app/hononeko/miru/adapter/plex`,
`miru-adapters/src/main/kotlin/app/hononeko/miru/adapter/jellyfin`, and
`miru-adapters/src/main/kotlin/app/hononeko/miru/adapter/silo`.

## 1. Provider Catalog, Configuration & API Schema

| Step | Files | Notes |
|---|---|---|
| Provider catalog | `miru-core/src/main/kotlin/app/hononeko/miru/adapter/MediaServerProviderDescriptor.kt`, `miru-core/src/main/kotlin/app/hononeko/miru/adapter/MediaServerProvider.kt` | Add a `MediaServerProviderDescriptor` entry to `MediaServerProviderCatalog.DESCRIPTORS` (which derives `BUILT_IN_SERVER_TYPES`, `ALL_SERVER_TYPES`, and `enabledServerTypes(...)` for optional `MiruFeature`-gated providers; used by `MediaServersConfig.kt` and verified against registered providers) |
| OpenAPI & web types | `miru-api/src/main/resources/openapi/openapi.yaml`, `web/src/lib/api/schema.d.ts` | Add `serverType` to `ConnectMediaServerRequest`/`ConnectMediaServerResponse` enums if manual connect is supported, then run `cd web && bun run api:gen` |
| Docs & env example | `docs/environment-variables.md`, `.env.example` | Document `MEDIA_SERVER_<KEY>_TYPE=<type>` and any provider-specific notes |
| Helm chart | `charts/miru/values.schema.json`, `charts/miru/values.yaml` | Add `<type>` to `mediaServers.servers[].type` enum |

## 2. Adapter, Optional Notification Source & `MediaServerProvider`

Create a package under `miru-adapters/src/main/kotlin/app/hononeko/miru/adapter/<type>/`. You do **not**
need a bespoke runtime manager—`ServerInstanceRuntime` manages credentials, hot-reload, session
reconciliation, and capability-gated sync workers for every provider.

| Component | Contract / Reference |
|---|---|
| `<Type>Dtos.kt` & `<Type>Mapper.kt` | Map upstream payloads into canonical `MediaServerModels.kt` types (`ActiveStreamSnapshot`, `StreamTechnicalInfo`, `MediaUser`, `LibrarySectionInfo`, `MediaItemDetails`) |
| `<Type>MediaServerAdapter.kt` | Implement `MediaServerAdapter` (core health, active sessions, artwork) plus only the applicable optional facets from `MediaServerAdapterFacets.kt` (`LibraryCatalogCapability`, `UserRosterCapability`, `SessionControlCapability`, `MediaDetailsCapability`, `HistoryExportCapability`, `ImageScalingCapability`, `RealtimeEventSource`) — `capabilities` derives automatically from `declaredCapabilities` and live facets; return `Either<MiruError, T>` (`UpstreamAuthError` on 401/403, `NotFound` on 404, `UpstreamUnavailable` on network/5xx), pin HTTP client with `SharedMediaServerHttpEngine` + `ServerOriginGuard` + `MediaServerHttpClient`, and never leak secrets in URLs, errors, or logs |
| `<Type>NotificationListener.kt` & `Parser.kt` | Optional: implement `MediaServerNotificationSource` (reusing `ReconnectingNotificationListener` / `BackoffPolicy` / `ConnectionState`) when `capabilities.supportsRealtime = true` (omit for polling-only providers) |
| `<Type>MediaServerProvider.kt` | Implement `MediaServerProvider`: declare `serverType`, `displayName`, `sortOrder`, `category`, `requiredFeature`, `supportedAuthMethods`, `capabilities: MediaServerCapabilities` (`supportsLibraries`, `supportsLibraryAccess`, `supportsUserRoster`, `supportsTermination`, `supportsRealtime`, `supportsDeepLinks`, `supportedMediaTypes`), `buildMediaItemUrl(...)`, `openConnection(...)`, and optional `revokeCredentials(...)` |

## 3. Registry Wiring & Capability Gating

1. Instantiate `<Type>MediaServerProvider` in `createBuiltInMediaServerProviders` in
   `miru-adapters/src/main/kotlin/app/hononeko/miru/adapter/providers/BuiltInMediaServerProviders.kt` and add it to the `providers` map.
2. `ServerInstanceRuntime`, `MediaServerRegistry`, `LibraryStatsCollector`, `MediaUserSyncService`,
   `MediaSectionAccessChecker`, `StreamControlService`, and `StreamGuardrailRunner` automatically
   respect `provider.capabilities`:
   - `supportsLibraries = false` skips `LibraryStatsCollector`, scheduled library jobs, and Library UI sync/filters.
   - `supportsLibraryAccess = false` skips `user_library_access` sync and authorizes linked server users in `MediaSectionAccessChecker` without per-section lookups.
   - `supportsUserRoster = false` skips `MediaUserSyncService`.
   - `supportsTermination = false` rejects manual termination cleanly (409), skips guardrail enforcement termination (while keeping `WARN` mode), and hides the UI Terminate button.
   - `supportsRealtime = false` forces polling-only mode, omits WebSocket status/metrics noise, and displays a healthy `Polling` indicator in the UI.
   - `supportsDeepLinks` + `buildMediaItemUrl(...)` control item deep links in `MediaDetailsService`.
3. Update frontend provider catalog & UI: register metadata/copy/capabilities in `web/src/lib/providers/registry.ts` (enforced 1:1 against backend `MediaServerProviderCatalog` by `web/src/lib/providers/catalogParity.test.ts`), add a glyph in `web/src/lib/components/miru/ServerProviderGlyph.svelte` (`ServerBadge.svelte`), and wire onboarding UI in `web/src/lib/components/miru/AddServerModal.svelte` (+ `web/src/lib/components/miru/add-server/` and any interactive onboarding routes/services like `PlexOAuth*` or `JellyfinQuickConnect*`).

## 4. Contract & Integration Tests

| Test File | What to Add |
|---|---|
| `miru-adapters/src/test/kotlin/app/hononeko/miru/adapter/MediaServerAdapterContractTest.kt` | Add a `MediaServerAdapterContractSpec.Harness` setting `expectedCapabilities` and provider-specific harness flags; verify provider `capabilities`, `sortOrder`, `MediaServerProviderCatalog` parity, and `buildMediaItemUrl(...)` |
| `miru-app/src/test/kotlin/app/hononeko/miru/adapter/MediaServerCapabilitiesTest.kt` | Verify runtime, sync, access, guardrail, and status behavior for any new capability combinations |
| `miru-app/src/test/kotlin/app/hononeko/miru/adapter/MediaServerRegistryAndMultiServerTest.kt` | Multi-server routing, status, and event merging |
| `miru-app/src/test/kotlin/app/hononeko/miru/adapter/MediaServerDisconnectAndRemoveTest.kt` | Disconnect (keep history) vs permanent delete |
| `web/e2e/helpers/` + `web/e2e/multi-server.spec.ts` | Mock upstream HTTP/WS server + E2E coverage if user-facing UI changed |

## 5. Keep Context in Sync

Add the new adapter package and any new routes to `domains/media-servers-and-realtime.md`
(and `domains/http-api-and-services.md`), then run `bun .context/sync-inventory.mjs --check`.
