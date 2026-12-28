# Domain: Authentication, RBAC & Security Controls

Scope: `auth/` (`oidc/`), HTTP security headers, log scrubbing, SSRF guards, and credential
encryption. Security threat model: `docs/security.md`. Route inventory: `http-api-and-services.md`.

## Auth Modes & Principal Resolution

`miru-api/src/main/kotlin/app/hononeko/miru/http/auth/AuthMiddleware.kt` registers the application-scoped
`MiruAuthContext` once via `Application.installMiruAuth(authService, config.auth, config.enabledFeatures())` (with
`installMiruAuthForTests(...)` for isolated route tests) and installs route-scoped `MiruAuthPlugin`
via declarative wrappers: `publicApi(...)`, `requireAuth(...)`, `requireAdmin(...)`,
`requireApiKey(...)`, and `requireFeatureFlag(...)` (`AuthAccess`: `PUBLIC`, `AUTHENTICATED`, `ADMIN`, `API_KEY_ADMIN`;
`AuthCapability`: `AUTH_ENABLED`, `LOCAL_LOGIN`, `OIDC`; optional `features: Set<MiruFeature>`). Auth and role checks run before capability and feature preconditions, which return RFC 7807
`409 Conflict` centrally (with `onError` hooks for OIDC callback HTML redirects and Tautulli `/api/v2`
envelopes). `miru-api/src/main/kotlin/app/hononeko/miru/http/auth/RouteAuthPolicyAudit.kt` runs
`verifyApiRouteAuthPolicies(application)` at `miruModule` setup so every leaf HTTP and SSE handler
under `/api` and `/tautulli` must carry exactly one explicit `RouteAuthPolicy` (merging nested
`requireFeatureFlag` selectors and failing closed if a feature gate is mounted outside an auth policy).

| Auth Mode (`AUTH_MODE`) | Behavior |
|---|---|
| `LOCAL` (default) | Local username/password accounts + optional OIDC alongside local login (`AUTH_ALLOW_LOCAL_LOGIN`) |
| `OIDC` | OIDC-only login (`OIDC_ENABLED=true` required); requires `OIDC_ADMIN_GROUPS` or `OIDC_USER_GROUPS` |
| `NONE` | No-login trusted-network mode: resolves a real persisted `ADMIN` row in `auth_accounts` (`AuthSource.NO_AUTH`) — preferring an existing active login `ADMIN` (or `MIRU_ADMIN_USERNAME`) else race-safely provisioning `id="system-noauth-admin"` (`auth_provider="NONE"`, reserved username `"__miru_noauth_admin__"`); promotes in-place on `NONE` -> `LOCAL`/`OIDC` |

Principal lookup order when `AUTH_MODE != NONE`:
1. `X-Api-Key` header -> `authService.authenticateApiKey(...)`
2. `Authorization: Bearer <key>` header -> `authService.authenticateApiKey(...)`
3. `miru_session` HTTP-only cookie -> `authService.authenticateCookie(...)`
4. Otherwise `401 Unauthorized` (or `403 Forbidden` if `requiredRole == MiruRole.ADMIN` and caller is `USER`).

## Auth & Crypto Components (`miru-core/.../auth`, `miru-auth/.../auth/service`, `miru-auth/.../auth/oidc`, `miru-api/.../http/auth`)

| Component | Path | Responsibility & Contracts |
|---|---|---|
| Auth domain services (`:miru-auth`, zero Ktor/HTTP deps) | `miru-auth/src/main/kotlin/app/hononeko/miru/auth/service` | `AuthService.kt` (facade + shared `AuthService.compose` composition helper), `AuthModels.kt`, `AuthDomainSupport.kt` (`AuthInvalidationBus`, `PasswordHashExecutor`, `SessionIssuer`), `CredentialAuthService.kt` (cookie/API-key/no-auth verify, singleflight cache, logout), `LocalAuthService.kt` (bootstrap, setup, local login, password change, providers), `AccountProfileService.kt` (profile resolution, display name/avatar CRUD & server import), `AccountManagementService.kt` (admin account CRUD, unclaimed profiles, media-user linking), `ApiKeyService.kt` (key CRUD & transactional `rotateApiKey`), `UserPreferencesService.kt` (preferences CRUD & `DEFAULT_*`/`ALLOWED_*` constants) |
| Principal & RBAC | `miru-core/src/main/kotlin/app/hononeko/miru/auth/MiruPrincipal.kt` | `MiruRole` (`ADMIN`/`USER`), `AuthSource`, `tenantScope()` (`TenantScope.AllUsers` for admin, `TenantScope.Users(linkedMediaUserIds)` for user), `scopedMediaUserIds()` (`null` for admin, `linkedMediaUserIds` for user), `canAccessMediaUser(...)`, `requireAdmin()` |
| Principal cache | `miru-auth/src/main/kotlin/app/hononeko/miru/auth/service/BoundedPrincipalCache.kt` | Bounded in-memory cache of resolved cookie/API-key/`NO_AUTH` principals with throttled `last_seen_at` / `last_used_at` activity writes, post-commit invalidation on account/link/session/key mutations, and bypass on HA multi-replica deployments (`!leaderElection.enabled && isLeader`, cleared on leadership handoff) |
| Profile auto-import | `miru-auth/src/main/kotlin/app/hononeko/miru/auth/service/AccountProfileAutoImporter.kt`, `miru-auth/src/main/kotlin/app/hononeko/miru/auth/service/ProfileImportSources.kt` | Imports avatar from a linked media server for email-linked SSO accounts (leaving display name live unless set) and re-syncs server users on manual profile import |
| Middleware, client IP & policy DSL | `miru-api/src/main/kotlin/app/hononeko/miru/http/auth/AuthMiddleware.kt`, `miru-api/src/main/kotlin/app/hononeko/miru/http/auth/AuthClientIp.kt` | `installMiruAuth(...)`, `installMiruAuthForTests(...)`, `publicApi(...)`, `requireAuth(...)`, `requireAdmin(...)`, `requireApiKey(...)`, `requireFeatureFlag(...)`, `RouteAuthPolicy`, `requireMiruPrincipal()`, `SESSION_COOKIE_NAME` (`miru_session`), and `resolveAuthClientIp(...)` |
| Route-tree policy audit | `miru-api/src/main/kotlin/app/hononeko/miru/http/auth/RouteAuthPolicyAudit.kt`, `miru-api/src/main/kotlin/app/hononeko/miru/http/RoutingTreeTraversal.kt` | `inspectMountedApiRoutes(...)`, `inspectApiRouteAuthPolicies(...)` & `verifyApiRouteAuthPolicies(...)` — walks Ktor `RoutingRoot` via shared `walkLeafRoutes(...)` to enforce exactly one explicit `RouteAuthPolicy` on every leaf HTTP and SSE handler under `/api` and `/tautulli`, and supports backend-to-OpenAPI route parity checks |
| Role & link modes | `miru-core/src/main/kotlin/app/hononeko/miru/auth/RoleMode.kt`, `miru-core/src/main/kotlin/app/hononeko/miru/auth/MediaUserLinkMode.kt` | `RoleMode` (`MANUAL` vs `OIDC_SYNC` for OIDC group syncing); `MediaUserLinkMode` (`MANUAL` vs `AUTO` for email-based linking) |
| Email auto-linker | `miru-auth/src/main/kotlin/app/hononeko/miru/auth/service/EmailMediaUserLinker.kt` | Links `OIDC` accounts in `AUTO` mode to media users matching their IdP-verified email; runs on OIDC sign-in, mode toggle, and after every user sync |
| Passwords | `miru-auth/src/main/kotlin/app/hononeko/miru/auth/service/PasswordHasher.kt`, `miru-core/src/main/kotlin/app/hononeko/miru/auth/PasswordPolicy.kt` | Argon2id hashing (BouncyCastle, isolated to `:miru-auth`) + password strength rules enforced on setup, password change, and `MIRU_ADMIN_PASSWORD` |
| Tokens & HMAC | `miru-core/src/main/kotlin/app/hononeko/miru/auth/TokenCrypto.kt` | `SecureRandom` token generation, SHA-256 / HMAC-SHA256 hashing (`AUTH_SESSION_SECRET` >= 32 chars); raw tokens/keys are never persisted |
| Encryption at rest | `miru-core/src/main/kotlin/app/hononeko/miru/auth/CredentialCrypto.kt` | AES-256-GCM (`v2:<iv>.<ct+tag>`) with HKDF-SHA256 purpose-separated subkeys (`CredentialPurpose`) and record-bound AEAD AAD derived from `MIRU_ENCRYPTION_KEY` (>= 32 chars), with backward-compatible `v1:` decryption; encrypts stored Plex/Jellyfin tokens, webhook secrets/headers, stateless OIDC tx cookies, S3 backup credentials, and external integration secrets |
| Rate limiting | `miru-auth/src/main/kotlin/app/hononeko/miru/auth/service/AuthRateLimiter.kt`, `miru-core/src/main/kotlin/app/hononeko/miru/auth/AdminProbeRateLimiter.kt` | Isolated per-category LRU fixed-window IP + per-account failure throttling for `/login`, `/setup`, `/me/password`, and OIDC `/login`/`/callback` (paired with `resolveAuthClientIp` in `http/auth/AuthClientIp.kt`), plus one shared `AdminProbeRateLimiter` (created in `createServerRuntime`) for server onboarding, Plex OAuth, Jellyfin Quick Connect, webhook tests, Tautulli/Tracearr import probes, Seerr tests, and backup S3 tests -> `429 TooManyRequests` with `Retry-After` |
| Session GC | `miru-auth/src/main/kotlin/app/hononeko/miru/auth/service/SessionCleanupService.kt` | Background periodic purge of expired rows in `auth_sessions` |
| OIDC stack | `miru-auth/src/main/kotlin/app/hononeko/miru/auth/oidc`, `miru-app/src/main/kotlin/app/hononeko/miru/oidc/client` | `OidcAuthService.kt` (pure JVM URL builder, PKCE `S256`, AES-256-GCM stateless / HMAC fallback tx cookies with bounded replay cache, group->role mapping, JIT account provisioning), `OidcClientPort.kt`, `OidcClient.kt` (hardened DNS-pinned OkHttp Ktor client via `HardenedHttpClientFactory` with redirects disabled/`NO_PROXY`, bounded streaming body reads, `OutboundUrlSafety` SSRF checks at TCP connect on discovery/token/JWKS/userinfo, JWKS caching in `:miru-app`), `OidcJwtVerifier.kt` (RSA/EC signature + claims validation), `OidcModels.kt` |

## HTTP, Privacy & SSRF Controls

| Control | Path | Contract |
|---|---|---|
| Security headers & CSP | `miru-api/src/main/kotlin/app/hononeko/miru/http/SecurityHeaders.kt` | Strict `default-src 'none'` CSP on `/api/*`, `/tautulli/*`, `/healthz`, `/readyz`, `/metrics`; SPA CSP extracts SHA-256 hashes of inline `<script>` tags from `index.html` at startup; sets `nosniff`, `DENY`, `Referrer-Policy`, `Permissions-Policy` |
| CSRF protection | `miru-api/src/main/kotlin/app/hononeko/miru/http/CsrfGuard.kt`, `miru-app/src/main/kotlin/app/hononeko/miru/Application.kt` | Application-level Fetch Metadata (`Sec-Fetch-Site`) + `Origin` (and `Referer` fallback) CSRF guard on unsafe `/api/*` methods (`POST`/`PUT`/`PATCH`/`DELETE`), allowing `same-origin`/`none`, matching target origin, or `MIRU_CORS_ALLOWED_ORIGINS`, while bypassing `X-Api-Key`/`Bearer` requests; OIDC logout is `POST /api/v1/auth/oidc/logout` gated on `AuthCapability.OIDC` |
| Request body limits | `miru-api/src/main/kotlin/app/hononeko/miru/http/RequestBodyLimit.kt`, `miru-api/src/main/kotlin/app/hononeko/miru/http/RoutingTreeTraversal.kt`, `miru-app/src/main/kotlin/app/hononeko/miru/Application.kt` | Caps JSON/general endpoints at 64 KiB (`DEFAULT_JSON_BODY_LIMIT_BYTES` -> RFC 7807 `413`), overridden declaratively on upload/chunk routes via `Route.routeBodyLimit(...)` (avatar `PUT` in `AuthRoutes.kt`; Tautulli multipart & chunk uploads in `AdminImportRoutes.kt`), installed across leaf routes via shared `walkLeafRoutes(...)` |
| Plex OAuth origin pinning | `miru-app/src/main/kotlin/app/hononeko/miru/Application.kt`, `miru-adapters/src/main/kotlin/app/hononeko/miru/adapter/plex/PlexOAuthClient.kt` | Pins `plexOAuthHttpClient` to `plexTvBaseUrl` via `ServerOriginGuard` (disabling redirects and preventing credential leakage off `plex.tv`), with target-pinned per-server clients for `verifyServerIdentity` |
| Query/token redaction | `miru-api/src/main/kotlin/app/hononeko/miru/http/RequestLogging.kt`, `miru-api/src/main/kotlin/app/hononeko/miru/http/ProblemDetails.kt` | Request logs record path only and strip query/fragment from `Location` redirects so OIDC `state`/`nonce`/ID tokens and Tautulli `apikey` never hit logs |
| Shared SSRF engine | `miru-core/src/main/kotlin/app/hononeko/miru/domain/OutboundUrlSafety.kt` | Unified pure IPv4/IPv6/IMDS/NAT64/6to4/non-canonical-IPv4/DNS validation shared by `IpAddressSafety`, `MediaServerUrlSafety`, `WebhookUrlSafety`, `S3EndpointUrlSafety`, and `OidcClient` (`OutboundIpPolicy`: `PUBLIC_ONLY`, `ALLOW_PRIVATE_BLOCK_LOOPBACK`, `ALLOW_PRIVATE_AND_LOOPBACK`) |
| Avatar SSRF defense | `miru-core/src/main/kotlin/app/hononeko/miru/artwork/IpAddressSafety.kt`, `miru-app/src/main/kotlin/app/hononeko/miru/artwork/runtime/OkHttpHttpsAvatarFetcher.kt` | Allowlisted avatar hosts (`plex.tv`, `gravatar.com`, `secure.gravatar.com`, Photon Plex path), DNS-pinned OkHttp HTTPS connect (`PUBLIC_ONLY` pool), private/loopback/link-local IP blocking |
| Webhook SSRF defense | `miru-core/src/main/kotlin/app/hononeko/miru/webhook/WebhookUrlSafety.kt`, `miru-app/src/main/kotlin/app/hononeko/miru/webhook/delivery/OkHttpWebhookHttpPoster.kt` | Blocks loopback (`127.0.0.0/8`, `::1`, `localhost`), cloud metadata (`169.254.0.0/16`, `fe80::/10`, `fd00:ec2::254`, `100.100.100.200`, metadata hostnames), local NAT64, non-canonical numeric IPv4 literals, unspecified/multicast IPs, and reserved `X-Miru-*` headers while pinning OkHttp connections to validated IPs (`ALLOW_PRIVATE_BLOCK_LOOPBACK` pool) and permitting RFC 1918 LAN / K8s cluster hosts |
| Library isolation | `miru-core/src/main/kotlin/app/hononeko/miru/service/MediaSectionAccessChecker.kt` | `USER` principals fail closed on media metadata & artwork endpoints unless their linked media user has access to the item's library section |
