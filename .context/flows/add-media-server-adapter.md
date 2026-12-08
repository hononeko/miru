# Flow: Add or Extend a Media Server Adapter

Checklist for adding a new media server backend or extending Plex/Jellyfin capabilities.
Domain map: `domains/media-servers-and-realtime.md`. Reference implementations:
`miru-app/src/main/kotlin/app/hononeko/miru/adapter/plex` and `miru-app/src/main/kotlin/app/hononeko/miru/adapter/jellyfin`.

## 1. Configuration & Packaging

| Step | Files | Notes |
|---|---|---|
| Typed config | `miru-core/src/main/kotlin/app/hononeko/miru/config/AppConfig.kt`, `miru-app/src/main/resources/application.conf` | Add `<Server>Config` (redact token/API key in `toString()`), parse in `AppConfigLoader`, validate URL + credential pairs |
| Docs & env example | `docs/environment-variables.md`, `.env.example` | Document every env var and default |
| Helm chart | `charts/miru/values.yaml`, `charts/miru/values.schema.json`, `charts/miru/templates/configmap.yaml`, `charts/miru/templates/secret.yaml`, `charts/miru/templates/_helpers.tpl` | Wire env vars, secret keys, and `existingSecret` conflict guards |

## 2. Adapter, Realtime Listener & Runtime Manager

Create a package under `miru-app/src/main/kotlin/app/hononeko/miru/adapter/<type>/`:

| Component | Contract / Reference |
|---|---|
| `<Type>Dtos.kt` & `<Type>Mapper.kt` | Map upstream payloads into canonical `MediaServerModels.kt` types (`ActiveStreamSnapshot`, `StreamTechnicalInfo`, `MediaUser`, `LibrarySectionInfo`, `MediaItemDetails`) |
| `<Type>MediaServerAdapter.kt` | Implement `MediaServerAdapter`; return `Either<MiruError, T>` (`UpstreamAuthError` on 401/403, `UpstreamUnavailable` on network/5xx); never include auth tokens in error messages or logs; override `mediaArtworkPath(...)` if paths differ from Plex |
| `<Type>NotificationListener.kt` & `Parser.kt` | WebSocket listener reusing `adapter/plex/BackoffPolicy.kt` and `ConnectionState`, emitting `MediaServerEvent` |
| `<Type>RuntimeManager.kt` | Implement `ManagedMediaServerRuntime`; load env override or AES-256-GCM DB token (`CredentialCrypto`); wire `DelegatingMediaServerAdapter` -> `SessionReconciler` -> `SessionStateEngine`; support `disconnect(serverId)` closing active sessions into history |

## 3. Multi-Server Registry & Lifecycle Wiring

1. Instantiate the runtime in `Application.kt` (`createMediaServerRuntimes`) and include it in
   `MediaServerRegistry(runtimes = ...)`.
2. Pass it in `additionalRuntimes` to `createSyncServices(...)` in `Application.kt` so it
   automatically gets:
   - `LibraryStatsCollector` + `onReloadLibrarySync` + composite `POST /api/v1/libraries/sync`
   - `PlexUserSyncService` + post-sync `EmailMediaUserLinker.relinkAll()`
   - Merged `sessionEvents` and `reconcileHealth` feeding SSE, `StreamGuardrailRunner`,
     `WebhookSourceRunner`/`WebhookRail`, and `MiruMetricsService`
3. Check `MediaServerRegistry.isEnvManaged` / `resolveCredentialSource` and
   `MediaServerManagementService.disconnectServer` for any provider-specific credential revocation.
4. If the server supports interactive UI onboarding (like `PlexOAuth*` or `JellyfinQuickConnect*`),
   add its service, routes (`http/`), OpenAPI paths, and Admin UI section (`web/src/routes/admin/+page.svelte`).

## 4. Contract & Integration Tests

| Test File | What to Add |
|---|---|
| `miru-app/src/test/kotlin/app/hononeko/miru/adapter/MediaServerAdapterContractTest.kt` | Add a `MediaServerAdapterContractSpec.Harness` verifying health, sessions, users, libraries, details, artwork, termination, and token redaction |
| `miru-app/src/test/kotlin/app/hononeko/miru/adapter/MediaServerRegistryAndMultiServerTest.kt` | Multi-server routing, status, and event merging |
| `miru-app/src/test/kotlin/app/hononeko/miru/adapter/MediaServerDisconnectAndRemoveTest.kt` | Disconnect (keep history) vs permanent delete |
| `web/e2e/helpers/` + `web/e2e/multi-server.spec.ts` | Mock upstream HTTP/WS server + E2E coverage if user-facing UI changed |

## 5. Keep Context in Sync

Add the new adapter package and any new routes to `.context/domains/media-servers-and-realtime.md`
(and `http-api-and-services.md`), then run `bun .context/sync-inventory.mjs --check`.
