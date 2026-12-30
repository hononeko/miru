# ADR-003: External Integrations Edge & Public API Abstraction (MRU-165 / MRU-167)

> **Status:** Accepted *(superseded in part by 2.12.0: `seerr_requests_cache` → `media_requests_cache`, `seerr_requests_sync` → `media_requests_sync` with `V88` upgrade migration)*  
> **Date:** 2026-12-15  
> **Scope:** `miru-core` (`integration/`, `config/`, `auth/CredentialCrypto`), `miru-persistence` (`external_integrations`, integration caches), `miru-api` (`http/`, `auth/AuthMiddleware`, `auth/RouteAuthPolicyAudit`, `openapi.yaml`), `miru-analytics` (`StatsResultCache`), `miru-app` (`integration/`, `runtime/IntegrationRuntime`, `ArchitectureBoundaryTest`)  
> **Related Work:** `MRU-261` (API feature gating & capabilities discovery), `MRU-262` (External Integrations edge, persistence & Konsist rules), `MRU-263` (Seerr client, `seerr_requests_sync` & Admin UI), `MRU-165` (Seerr zombie request detection), `MRU-167` (Request-to-Play funnel analytics), `MRU-236` / `MRU-237` (5-module Gradle hexagonal split), [`docs/compatibility.md`](../compatibility.md), [`docs/integrating.md`](../integrating.md)

---

## 1. Decision

1. **Formalize an outbound External Integrations edge (`integration/`) for non-media-server APIs where Miru acts as an HTTP client**, starting with Seerr (`MRU-165` / `MRU-167`). Place pure ports and canonical models in `:miru-core` (`integration/`), orchestration services in `:miru-core` (`service/`), and concrete Ktor clients, Anti-Corruption Layer (ACL) wire mappers, shared hardened HTTP primitives, and `IntegrationRuntime` wiring in `:miru-app`. Lock package boundaries in `ArchitectureBoundaryTest.kt` immediately and defer extracting a sixth `:miru-integrations` Gradle module until the edge grows to earn it.
2. **Gate external integrations behind flat env/HOCON feature flags matching `ENABLE_TAUTULLI_COMPAT_API`** (e.g. `ENABLE_SEERR_INTEGRATION=false` / `miru.integrations.seerr.enabled = false`). Do not introduce a fine-grained dynamic feature-flag subsystem or namespace hierarchy. When a flag is `false`, Miru constructs no HTTP client, registers no scheduled sync job, and fails closed on gated API routes with RFC 7807 `409 Conflict` (`MiruError.Conflict` -> `https://miru.hononeko.app/errors/conflict`), matching `AuthCapability` and media-server capabilities.
3. **Store external integration connections in a shared `external_integrations` table** (`id` PK, `UNIQUE(integration_type)`, `base_url`, AES-256-GCM `encrypted_secret` using a dedicated `CredentialPurpose`, `config_json`, `enabled`, timestamps) behind a clean repository port in `:miru-core`. Pair this with dedicated normalized cache tables (e.g. `seerr_requests_cache`) for analytics/hygiene joins requiring SQLite + PostgreSQL query parity.
4. **Keep `/api/v1` as Miru's single versioned, OpenAPI-governed, SemVer-covered public API** rather than splitting a parallel external-only API surface. Strengthen `:miru-api` as a thin **driving-adapter layer** with declarative auth + feature capability gates, startup route policy auditing, and read-only capability discovery for both the bundled SvelteKit PWA and third-party consumers.

---

## 2. Context & Architectural Drivers

Miru's backend already enforces a compile-time and Konsist-verified hexagonal architecture across five coarse Gradle subprojects (`:miru-core`, `:miru-analytics`, `:miru-persistence`, `:miru-api`, `:miru-app`):

- **Media server driven edge:** Pure ports (`adapter/MediaServerAdapter`, `MediaServerProvider`) in `:miru-core`, concrete provider adapters (`adapter/{plex,jellyfin,silo}`) and hardened HTTP primitives (`SharedMediaServerHttpEngine`, `ServerOriginGuard`) in `:miru-app`.
- **Importer ACL edge:** Source-agnostic canonical DTOs & inbound port (`importer/core/`) isolated from Tautulli and Tracearr source translators.
- **Persistence driven edge:** Pure repository ports in `:miru-core` / `:miru-analytics` backed 1:1 by Exposed SQLite + PostgreSQL implementations in `:miru-persistence`.
- **HTTP driving edge:** Route modules, OpenAPI contract (`openapi.yaml`), and fail-closed `RouteAuthPolicy` / `AuthCapability` middleware in `:miru-api`.

`MRU-165` (Seerr zombie request detection) and `MRU-167` (Request-to-Play funnel analytics) introduce Miru's first ongoing **outbound third-party ecosystem integration** (as opposed to media servers, one-off history importers, or push-only outbound webhooks). Currently Miru only serves *inbound* Seerr traffic via `/tautulli/{serverRef}/api/v2`. Adding Seerr—and leaving a clean path for future ecosystem clients such as Radarr, Sonarr, or Maintainerr—raises three structural questions:

1. **Isolation & maintainability:** How do we prevent third-party wire DTOs, HTTP security logic, and sync lifecycle plumbing from leaking into `:miru-core` or `:miru-analytics`?
2. **Opt-in operational safety:** How do operators cleanly enable or disable an entire external integration without background noise, dangling scheduled jobs, or scattered `if (enabled)` checks?
3. **Public API stability without over-engineering:** How should Miru's own public HTTP API expose integration configuration and analytics cleanly while preserving [`docs/compatibility.md`](../compatibility.md) SemVer guarantees?

---

## 3. Outbound Edge: External Integrations (`Miru as API Client`)

```text
  Driving Edge (Inbound)               Core Hexagon                       Driven Edge (Outbound)
  ──────────────────────         ──────────────────────────────         ──────────────────────────────
  :miru-api                      :miru-core & :miru-analytics           :miru-persistence
   ├─ /api/v1/* (REST/SSE) ───▶   ├─ domain/                             ├─ external_integrations
   ├─ /tautulli/* (Compat)        ├─ service/ & analytics/               └─ seerr_requests_cache, ...
   ├─ Auth + Feature Gates        ├─ adapter/ (media server ports) ────▶ :miru-app/adapter/* (Plex, JF, Silo)
   └─ openapi.yaml contract       └─ integration/ (API client ports) ──▶ :miru-app/integration/* (Seerr, ...)
                                                                         └─ :miru-app/runtime/IntegrationRuntime
```

### 3.1 Package & Module Boundaries

Following the `MRU-236` → `MRU-237` playbook, package boundaries are enforced immediately via Konsist in `ArchitectureBoundaryTest.kt` without creating a premature sixth Gradle module:

| Module | Package | Responsibility & Constraints |
|---|---|---|
| `:miru-core` | `app.hononeko.miru.integration` | Pure ports & canonical domain models (`IntegrationType`, `MiruFeature`, `IntegrationConfig`, `IntegrationTestResult`, capability-oriented ports such as `MediaRequestClientPort` returning canonical `ExternalMediaRequest` records). **Zero Ktor, Exposed, SQL, persistence table/repo, HTTP, analytics, service, or concrete vendor imports.** |
| `:miru-core` | `app.hononeko.miru.service` | Orchestration services (`ExternalIntegrationService`, `SeerrRequestSyncService`) depending only on `integration/` ports, `persistence.repository` ports, and `CredentialCrypto` (matching `MediaServerOnboardingService`, `WebhookService`, and `DatabaseBackupService`). |
| `:miru-persistence` | `app.hononeko.miru.persistence.{table,repository}` | `ExternalIntegrationsTable` + `ExposedExternalIntegrationRepository` and capability-specific cache tables/repos (e.g. `SeerrRequestsCacheTable` + `ExposedSeerrRequestRepository`) with 1:1 SQLite & PostgreSQL Flyway migrations and shared Kotest contract specs. |
| `:miru-app` | `app.hononeko.miru.integration.http` | Shared hardened outbound HTTP client factory reusing `createHardenedMediaServerHttpClient` (`SharedMediaServerHttpEngine`), `ServerOriginGuard`, `MediaServerUrlSafety`, `Redirect.NEVER`, `AdminProbeRateLimiter`, `UrlRedactor`, and standard timeout / `429 Retry-After` handling. |
| `:miru-app` | `app.hononeko.miru.integration.<provider>` (e.g. `integration.seerr`) | Concrete Ktor client (`KtorSeerrClient`), wire JSON DTOs, and Anti-Corruption Layer mapper translating vendor payloads into canonical `:miru-core` models. Vendor packages must never cross-import each other or touch persistence/HTTP/analytics. |
| `:miru-app` | `app.hononeko.miru.runtime.IntegrationRuntime` | `RuntimeBundle` implementing `LeaderManagedLifecycle` & `CacheInvalidatable`: wires enabled clients, registers leader-gated jobs in `ScheduledJobService`, invalidates `StatsResultCache` after syncs, and drains cleanly on shutdown / HA step-down. |

**Why capability-oriented ports + ACL?**  
Core services and analytics queries consume canonical domain models (`ExternalMediaRequest`, `ExternalMediaRequester`), never Seerr JSON payloads. Seerr, Overseerr, and Jellyseerr all share the `/api/v1/request` + `X-Api-Key` contract today, and minor field differences (e.g. Plex `ratingKey` vs. Jellyfin `jellyfinMediaId`, `ratingKey4k` vs. `jellyfinMediaId4k`, optional `mediaAddedAt`) stay completely contained inside `integration/seerr/`.

### 3.2 Shared `external_integrations` Persistence & Secret Hygiene

External integration connection records live in a single shared table, `external_integrations` (SQLite + PostgreSQL 1:1 parity):

- **`id`** (`TEXT`/`VARCHAR` PK, UUID): Immutable record ID used as record-bound AEAD AAD when encrypting credentials.
- **`integration_type`** (`TEXT`/`VARCHAR` `NOT NULL`, `UNIQUE`): Enum-backed identifier (e.g. `SEERR`). Keeping `id` as PK with a separate `UNIQUE(integration_type)` constraint keeps singleton-per-provider semantics simple today while allowing multi-instance support later via a non-breaking constraint drop.
- **`base_url`** (`TEXT`/`VARCHAR` `NOT NULL`): Normalized, SSRF-validated base URL (`MediaServerUrlSafety`).
- **`encrypted_secret`** (`TEXT`/`VARCHAR` nullable): AES-256-GCM (`v2:<iv>.<ct+tag>`) ciphertext encrypted with `CredentialCrypto` using a new dedicated `CredentialPurpose.EXTERNAL_INTEGRATION_SECRET` bound to `recordId = id`.
- **`config_json`** (`TEXT`/`VARCHAR` `NOT NULL` default `'{}'`): Non-secret, provider-specific JSON settings validated into typed models at the `:miru-core` service boundary.
- **`enabled`**, **`created_at_ms`**, **`updated_at_ms`**: Standard lifecycle timestamps and admin pause/enable toggle independent of the boot-time feature flag.
- **Direct DB reads (no snapshot cache):** Integration config is read only by admin CRUD endpoints and periodic sync jobs (never on hot SSE/playback paths), so `ExternalIntegrationRepository` reads directly from the database like `backup_s3_config` — avoiding unnecessary cache-invalidation plumbing across HA replicas.

**Secret invariants:**
- Secrets (API keys, bearer tokens) must **never** be placed in `config_json`, logged, or returned in HTTP responses (read DTOs return `hasApiKey: true/false` or `configured: true/false`).
- Domain/config models holding plaintext secrets must redact them in `toString()`.
- Synced domain data (such as Seerr requests for `MRU-165`/`MRU-167`) belongs in **dedicated relational cache tables** (e.g. `seerr_requests_cache`), not inside `config_json`, so SQLite and PostgreSQL analytics/hygiene queries can join indexed columns against `media_entities`, `media_entity_guids`, `media_items_cache`, `users`, and `playback_history`.

### 3.3 Flat Env/HOCON Feature-Flag Gating

Each external integration is gated by a single top-level boolean flag in `AppConfig` (`env > application.conf > default`), directly matching `ENABLE_TAUTULLI_COMPAT_API` (and mirrored across `.env.example`, `docs/environment-variables.md`, and `charts/miru/{values.yaml,values.schema.json,templates/configmap.yaml}`):

| Feature | Env Var | HOCON Key | Default |
|---|---|---|---|
| Tautulli compat *(existing)* | `ENABLE_TAUTULLI_COMPAT_API` | `miru.tautulliCompat.enabled` | `false` |
| Seerr integration (`MRU-165`/`MRU-167`) | `ENABLE_SEERR_INTEGRATION` | `miru.integrations.seerr.enabled` | `false` |

When an integration flag is `false`:
1. `IntegrationRuntime` does **not** instantiate the HTTP client or register its scheduled job (e.g. `seerr_requests_sync`) in `ScheduledJobService` — keeping **Admin → Tasks** clean and avoiding idle background work.
2. HTTP routes remain mounted and documented in `openapi.yaml`, guarded by a declarative feature gate evaluated **after** authentication/RBAC (so unauthenticated callers receive `401`/`403` rather than probing enabled features) and failing closed with RFC 7807 **`409 Conflict`** (`MiruError.Conflict` -> `type = https://miru.hononeko.app/errors/conflict`), matching `AuthCapability` and media-server capability errors in `docs/integrating.md`.
3. Any existing database rows in `external_integrations` or `seerr_requests_cache` are left intact so re-enabling the flag later is lossless, while reads/writes/syncs are blocked while disabled.

---

## 4. Inbound Edge: Public API Abstraction (`Miru as API Server`)

### 4.1 Decision: Keep One Versioned `/api/v1` Surface — Strengthen `:miru-api` as a Driving Adapter

We evaluated two options for structuring Miru's public API:

| Option | Description | Trade-offs |
|---|---|---|
| **A: Single versioned `/api/v1` + thin driving-adapter discipline** *(chosen)* | Keep `/api/v1` (`openapi.yaml`, SemVer-covered per `docs/compatibility.md`) as the sole native API for both the SvelteKit PWA and external consumers (`X-Api-Key` / `Bearer`). Enforce clean route → core port separation, declarative auth + feature gates, and capability discovery. | Zero breaking changes; one OpenAPI spec; no duplicated DTOs, RBAC suites, or docs; `/api/v2` remains trivially mountable later as a sibling driving adapter over the same core ports if a breaking change ever arises. |
| **B: Split `/api/public/v1` vs. internal UI `/api/internal/*`** *(rejected)* | Maintain separate external consumer routes and internal PWA routes. | Breaking migration for existing `/api/v1` consumers (or long-term duplication); doubles route/DTO/test/OpenAPI surface area; over-engineered for a self-hosted service where external automation and the PWA need the same resources. |

`docs/compatibility.md` and `docs/integrating.md` already define `/api/v1` as Miru's stable, OpenAPI-backed public contract and already use `409 Conflict` + capability discovery (`GET /api/v1/servers` `capabilities`, `AuthCapability`) for optional features. Option A builds directly on that contract without breaking anything.

### 4.2 Concrete Rules for the `:miru-api` Driving Edge

1. **Thin Driving Adapters Only:** `:miru-api` route modules translate HTTP/SSE inputs, enforce auth/feature policies, invoke framework-free use-case services/ports in `:miru-core` and `:miru-analytics`, map results to versioned DTOs, and translate `MiruError` to RFC 7807 Problem Details. Routes must never import concrete outbound clients (`integration.seerr..`), persistence tables, or `runtime..`.
2. **Sibling Driving Surfaces:** Native REST/SSE (`/api/v1/*`), opt-in compatibility layers (`/tautulli/{serverRef}/api/v2`), and CLI entrypoints (`miru import`, `miru backup`) are peer driving adapters calling into the same `:miru-core` / `:miru-analytics` hexagon.
3. **Declarative Feature Gates Audited at Startup (No Nested Policies):** Because `RouteAuthPolicyAudit.kt` intentionally rejects nested `RouteAuthPolicy` declarations and `MiruAuthPlugin` enforces auth (`401`/`403`) before capability checks (`409`), feature gates attach directly to `RouteAuthPolicy` (e.g. `features: Set<MiruFeature> = emptySet()` evaluated via `MiruAuthContext.enabledFeatures`, defaulting to `emptySet()` so existing `installMiruAuthForTests` callers stay source-compatible). Routes declare `requireAdmin(features = setOf(MiruFeature.SEERR))` (or `requireAuth(...)`), fail closed centrally with `MiruError.Conflict` (`409`), and appear automatically in `RouteAuthPolicy.describe()` and `verifyApiRouteAuthPolicies` startup audits.
4. **Capability Discovery for UI & External Clients (`GET /api/v1/system/capabilities`):** Expose non-sensitive enabled feature flags via a lightweight authenticated endpoint (`requireAuth`, `Cache-Control: no-store`, e.g. `{ features: { seerrIntegration: Boolean, tautulliCompatApi: Boolean } }`), while keeping connection details (`configured`, `baseUrl`, `hasApiKey`) strictly on `ADMIN`-only `/api/v1/admin/integrations/*` endpoints. This lets:
   - SvelteKit hide Seerr settings, Zombie Requests, and Request Funnel cleanly when `ENABLE_SEERR_INTEGRATION=false`, and show a setup prompt when enabled-but-unconfigured, without modifying `/api/v1/auth/me`.
   - External automation clients (n8n, Maintainerr, scripts) probe enabled integrations deterministically before calling gated endpoints, matching `docs/integrating.md`'s existing server-capability discovery pattern.
5. **Clear Surface Organization inside `/api/v1`:**
   - Integration connection management lives under `/api/v1/admin/integrations/*` (`requireAdmin`, `leaderOnly` on mutations & connection tests, rate-limited via `AdminProbeRateLimiter`).
   - Consumer/analytics read endpoints live naturally alongside their domain resources (e.g. `/api/v1/libraries/zombie-requests`, `/api/v1/stats/request-funnel*`), gated by `features = setOf(MiruFeature.SEERR)` on `RouteAuthPolicy` and documented with explicit OpenAPI tags.

---

## 5. Konsist Architectural Invariants

When the first external integration (`MRU-165`) is implemented, add the following boundary assertions to [`ArchitectureBoundaryTest.kt`](../../miru-app/src/test/kotlin/app/hononeko/miru/ArchitectureBoundaryTest.kt):

1. **`integration` root contracts (`:miru-core`)** have zero `io.ktor`, `org.jetbrains.exposed`, `java.sql`, `persistence.table`, `persistence.repository`, `http`, `analytics`, `service`, `runtime`, `integration.http`, or concrete provider (`integration.seerr`, etc.) imports.
2. **Concrete integration providers (`integration.<provider>..`)** cannot cross-import sibling providers or reach into `persistence.table`, `persistence.repository`, `persistence.rollup`, `http`, `analytics`, `session`, or concrete media-server adapters (`adapter.plex`, `adapter.jellyfin`, `adapter.silo`).
3. **Core and analytics services (`service..`, `analytics.service..`, `analytics.patterns..`)** never import concrete integration adapters (`integration.http..`, `integration.seerr..`).
4. **Domain/subsystem packages** (`integration..` included) never import `runtime..`.

---

## 6. How `MRU-165` and `MRU-167` Map Onto This Architecture

| Layer | `MRU-165` (Seerr Sync & Zombie Requests) | `MRU-167` (Request-to-Play Funnel Analytics) |
|---|---|---|
| **Config (`:miru-core` / `:miru-app`)** | `ENABLE_SEERR_INTEGRATION` (`false`), `CredentialPurpose.EXTERNAL_INTEGRATION_SECRET` | Reuses `ENABLE_SEERR_INTEGRATION` |
| **Outbound Port (`:miru-core`)** | `IntegrationType.SEERR`, `MediaRequestClientPort`, canonical `ExternalMediaRequest` / `ExternalMediaRequester`, `ExternalIntegrationRepository`, `SeerrRequestRepository`, `SeerrIntegrationService`, `SeerrRequestSyncService`, zombie-request query service | Funnel & per-requester analytics services in `:miru-analytics` reading via `SeerrRequestRepository` / `AnalyticsQueryRepository` + `StatsResultCache` invalidation on sync |
| **Persistence (`:miru-persistence`)** | Dual-DB Flyway migrations for `external_integrations` + `seerr_requests_cache`; Exposed repos + SQLite/PostgreSQL contract specs | Dual-DB funnel & time-to-first-play SQL queries (1:1 SQLite/PostgreSQL parity) |
| **Outbound Adapter & Runtime (`:miru-app`)** | `integration/http/` shared helpers, `integration/seerr/KtorSeerrClient` (`X-Api-Key`, paginated `GET /api/v1/request`, authenticated probe), `IntegrationRuntime` registering leader-gated `seerr_requests_sync` job | Hooks `StatsResultCache` invalidation from `seerr_requests_sync` in `IntegrationRuntime` |
| **Inbound API (`:miru-api`)** | Declarative `MiruFeature.SEERR` gate on `RouteAuthPolicy`, `GET /api/v1/system/capabilities` (`requireAuth`), `/api/v1/admin/integrations/seerr*` (`ADMIN` + `leaderOnly`), `/api/v1/libraries/zombie-requests` (`ADMIN`), `openapi.yaml` | `/api/v1/stats/request-funnel` & `/api/v1/stats/request-funnel/requesters` (`ADMIN`, `features = setOf(MiruFeature.SEERR)`), `openapi.yaml` |
| **Frontend (`web/`)** | Generated `schema.d.ts`, capability-gated Seerr settings in **Admin** and **Zombie Requests** tab under **Libraries → Hygiene** (CSV export + setup prompt) | Capability-gated **Request Funnel** view (funnel KPIs, time-to-first-play buckets, sortable requester leaderboard) |

---

## 7. Consequences & Revisit Triggers

### Consequences
- **Clean, testable integration boundary:** Core services, analytics queries, and HTTP routes can be unit-tested with fake `MediaRequestClientPort` implementations and zero Ktor client/server scaffolding.
- **Safe opt-in rollout:** Operators who do not use Seerr keep `ENABLE_SEERR_INTEGRATION=false` (the default) and pay zero background sync, HTTP client, or UI clutter cost.
- **Consistent security posture:** Every external client automatically inherits Miru's SSRF validation, origin pinning, redirect blocking, probe rate-limiting, AEAD credential encryption, and log redaction.
- **Zero breaking API churn:** `/api/v1` remains the single SemVer-covered API with additive capability discovery and consistent `409 Conflict` feature gating.

### When to Revisit This Decision
1. **Extract a `:miru-integrations` Gradle module** when Miru ships `>= 3` external integrations (e.g. Seerr + Radarr/Sonarr + Maintainerr) or when integration adapters measurably increase `:miru-app` compile/test scope.
2. **Allow multi-instance external integrations** if users need multiple instances of the same provider (e.g. separate 1080p and 4K Seerr servers): drop `UNIQUE(integration_type)` on `external_integrations` and add a display name / server-scope column without rewriting `CredentialCrypto` AAD bindings or the core port.
3. **Introduce `/api/v2` or split external vs. UI APIs** only if Miru faces genuinely incompatible breaking contract changes or needs divergent SLAs/auth models for third-party API consumers versus the bundled PWA.

---

## 8. Addendum (MRU-325): Bidirectional Canonical Requests & Issues SPI

To unify media-server-backed request/issue providers (such as Silo in `:miru-adapters`) and external-integration-backed providers (such as Seerr in `:miru-app`) behind a single Anti-Corruption Layer without Silo/Seerr branching in core, analytics, persistence, or HTTP layers:

- **Pure SPI packages in `:miru-core`:** `app.hononeko.miru.canonical`, `app.hononeko.miru.requests`, and `app.hononeko.miru.issues` define framework-free models (`CanonicalSourceRef`, `CanonicalPage`, `CanonicalAccessMode`, `CanonicalMirrorRef`, `CanonicalMediaRequest`, `CanonicalMediaIssue`, sealed decision types), bidirectional ports (`CanonicalRequestProvider`, `CanonicalIssueProvider`), and async, non-decrypting, fault-isolated composite registry ports (`CanonicalRequestSourceRegistry`, `CanonicalIssueSourceRegistry`).
- **Dual-edge binding:** Media servers expose optional binder facets (`MediaRequestsCapability`, `MediaIssuesCapability`) on `MediaServerAdapter` (forwarded via hot-reload-safe delegating providers in `DelegatingMediaServerAdapter`), while external integrations contribute providers via generic hooks on `ActivatedExternalIntegration` (`ExternalIntegrationModule.kt`). Both are combined by `CompositeCanonicalRequestSourceRegistry` and `CompositeCanonicalIssueSourceRegistry` in `:miru-app`.
- **Shared Ktor-free contract specs:** `CanonicalRequestProviderContractSpec` and `CanonicalIssueProviderContractSpec` live in `:miru-core` `testFixtures` and verify both Silo and Seerr adapters against uniform pagination, validation, deep-link, decision round-trip, `UpstreamAuthReason`, `429 Retry-After`, and secret-redaction invariants.
