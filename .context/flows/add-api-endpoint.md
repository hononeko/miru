# Flow: Add or Change an HTTP Endpoint

End-to-end checklist for any `/api/v1` endpoint change. Domain maps: `domains/http-api-and-services.md`,
`domains/auth-and-security.md`, `domains/frontend-web.md`.

## 1. Service & Domain Layer

| Step | Where | Contract |
|---|---|---|
| Business logic | `miru-services/src/main/kotlin/app/hononeko/miru/service/` (or `miru-analytics/src/main/kotlin/app/hononeko/miru/analytics/service/`) | Return `Either<MiruError, T>` using `either { ... }` (`Raise<MiruError>`); never throw domain exceptions |
| RBAC scoping | `miru-core/src/main/kotlin/app/hononeko/miru/auth/MiruPrincipal.kt` | Use `principal.requireAdmin()`, `principal.scopedMediaUserIds()`, or `principal.requireMediaUserAccess(...)` |
| Library/media access | `miru-core/src/main/kotlin/app/hononeko/miru/access/MediaSectionAccessChecker.kt` | Enforce section-level access for `USER` principals on any direct media metadata or artwork lookup (fail closed) |
| Multi-server filtering | `serverId` query param | Support optional `serverId` where queries span servers; resolve per-server adapters through `MediaServerRegistry.adapterForServer(serverId)` |

## 2. Route, DTOs & Wiring

| Step | Where | Contract |
|---|---|---|
| Request/Response DTOs | `miru-api/src/main/kotlin/app/hononeko/miru/http/*Dtos.kt` | `@Serializable` classes using `MiruJson` (`explicitNulls = false`, `encodeDefaults = true`); never serialize secrets or tokens |
| Route handler | `miru-api/src/main/kotlin/app/hononeko/miru/http/*Routes.kt` (or `miru-api/src/main/kotlin/app/hononeko/miru/analytics/http/`) | Wrap every `/api` handler in exactly one declarative policy (`publicApi(...)`, `requireAuth(...)`, `requireAdmin(...)`, or `requireApiKey(...)` from `AuthMiddleware.kt`, adding `AuthCapability` preconditions or `requireFeatureFlag(MiruFeature.*)` where mode/feature-gated); do not thread `authService`/`authMode` unless handlers call `authService` directly; extract principal with `call.requireMiruPrincipal().bind()`; respond with `call.respondEither(result)` |
| Mount route | `miru-app/src/main/kotlin/app/hononeko/miru/Application.kt`, `miru-app/src/main/kotlin/app/hononeko/miru/runtime/` | Wire new route function in `miruModule()` or `registerAuthenticatedRoutes()` (and wire new services in the matching `*Runtime.kt` bundle, `RouteDependencyBundles.kt`, and `ServiceFactories.kt`); `verifyApiRouteAuthPolicies(this)` runs at startup to fail fast on any unannotated or nested-policy `/api` route |

Reference route modules:
- Scoped user/admin read + SSE: `miru-api/src/main/kotlin/app/hononeko/miru/http/StreamsAndUsersRoutes.kt`
- Admin CRUD + validation: `miru-api/src/main/kotlin/app/hononeko/miru/http/WebhookRoutes.kt`

## 3. OpenAPI & Frontend Contract

1. Update `miru-api/src/main/resources/openapi/openapi.yaml` (path, parameters, request/response schemas, Problem Details errors, security requirements). Check `docs/compatibility.md` before renaming or removing fields.
2. Regenerate the TypeScript OpenAPI types:
   ```bash
   cd web && bun run api:gen
   ```
   This updates `web/src/lib/api/schema.d.ts` (CI fails on `bun run api:check` if out of sync).
3. Export new type aliases in `web/src/lib/api/types.ts` and call the endpoint via `api` + `unwrap()` from `web/src/lib/api/client.ts`.

## 4. Tests

| Layer | Where | What to Cover |
|---|---|---|
| Backend route tests | `miru-app/src/test/kotlin/app/hononeko/miru/http/*RoutesTest.kt` | Kotest `FunSpec` with `testApplication`: 2xx happy path, `400` validation errors, `401` unauthenticated, `403` `USER` vs `ADMIN` / unlinked scope, RFC 7807 `application/problem+json` body |
| Frontend unit tests | Colocated `*.test.ts` under `web/src/` | Store/component behavior and `MiruApiError` handling (`cd web && bun run test`) |
| E2E (if user-visible flow) | `web/e2e/*.spec.ts` | End-to-end journey against the real fat JAR (`cd web && bun run test:e2e`) |

## 5. Pitfalls

- **Never log query strings or tokens:** `RequestLogging.kt` and `ProblemDetails.kt` log `request.path()` only; follow the same rule in custom route logs.
- **SSE & streaming:** If adding an SSE endpoint, exclude its path from Ktor `Compression` in `Application.kt` (`installResponseCompression`) and bypass it in `web/src/service-worker.ts`.
- **Static fallback collisions:** `StaticWebRoutes.kt` reserves `/api`, `/healthz`, `/readyz`; top-level paths outside those are caught by the SPA fallback.
- **Request body limit (64 KiB):** `RequestBodyLimit.kt` caps JSON/general endpoints at 64 KiB (`413`); explicitly exempt larger upload endpoints in `Application.kt` / the route module.
- **Follower mode (`Route.leaderOnly`):** Wrap SSE or endpoints backed by pod-local leader state (such as chunked upload staging) in `Route.leaderOnly` (`LeaderOnlyPlugin.kt`) so followers answer `503` + `Retry-After`.
- **Fail-closed API route audit:** Every leaf HTTP and SSE handler under `/api` must be wrapped in exactly one `RouteAuthPolicy` (`publicApi`, `requireAuth`, `requireAdmin`, or `requireApiKey`, optionally combined with `requireFeatureFlag`) with no nested auth policies; `miruModule` runs `verifyApiRouteAuthPolicies(this)` at startup and `RouteAuthPolicyTest` enforces the full route tree. For isolated route tests outside `miruModule`, call `application.installMiruAuthForTests(...)`.
- **Keep `.context/` in sync:** If you added a new `*Routes.kt` file, add it to `.context/domains/http-api-and-services.md` and run `bun .context/sync-inventory.mjs --check`.
