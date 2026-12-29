# ADR-006: Inbound Webhook Receiver Architecture & Technical Design

> **Status:** Proposed  
> **Date:** 2026-12-29  
> **Scope:** Receiver platform subsystem across `:miru-core` (`webhook/inbound/`, `persistence/model/`, `persistence/repository/`, `auth/CredentialCrypto`), `:miru-runtime` (`webhook/inbound/engine/`), `:miru-services` (`service/InboundWebhookService`), `:miru-persistence` (`persistence/table/`, `persistence/exposed/`, `persistence/webhook/`), `:miru-api` (`http/InboundWebhookRoutes`, `http/auth/AuthMiddleware`, `http/CsrfGuard`, `openapi.yaml`), and `:miru-app` (`runtime/`, `metrics/`, `ArchitectureBoundaryTest`)  
> **Related Work:** `MRU-371` (Provider-agnostic Inbound Webhook Receiver platform), [`ADR-003`](adr-003-external-integrations-and-api-edges.md) (External Integrations edge & `/api/v1` API discipline), [`docs/security.md`](../security.md), [`docs/webhooks.md`](../webhooks.md), [`docs/compatibility.md`](../compatibility.md)

---

## 1. Scope & Non-Goals

This ADR defines the **provider-agnostic Inbound Webhook Receiver subsystem** — Miru's authenticated HTTP ingress edge for external push events.

### In Scope
- Receiver role and trigger semantics (nudge-only ingress vs. direct state mutation).
- Endpoint identity, least-privilege scoping, and credential/signature verification (`BEARER_TOKEN`, `HEADER_TOKEN`, `HMAC_SHA256`), including optional `MIRU_ENCRYPTION_KEY` semantics.
- HTTP ingress pipeline, route auth policy auditing, CSRF boundary, raw-body caps, `Content-Encoding` defense, and two-tier rate limiting.
- Pluggable SPI for secret-stripped payload classification and topic-based trigger handling.
- Starvation-free coalescing, cooldown, trailing-edge execution, and overflow state machine (`InboundTriggerCoordinator`).
- Multi-replica PostgreSQL HA handling (`followerSafe` + leader-only `LISTEN/NOTIFY` relay + lifecycle ordering).
- Persistence schema (SQLite + PostgreSQL parity), monotonic receipt telemetry, bounded observability, and 10-module hexagonal/Konsist boundaries.

### Explicitly Out of Scope (Follow-Up Integration Work)
- Concrete vendor classifiers and onboarding UIs (e.g., Seerr, Silo, Radarr/Sonarr, Plex/Jellyfin) — those plug into the SPI defined here in subsequent work without changing the receiver core.
- Domain-side optimizations such as single-source partial syncs (`syncSource(...)`) inside `MediaRequestSyncService`, `ReportedIssueSyncService`, or `LibraryStatsCollector`.
- Native persistent push channels (e.g., Silo WebSocket channels on `/api/v2/events/ws`), which should be preferred over HTTP webhooks whenever an upstream media server already maintains a socket with Miru.

---

## 2. Decision Summary

1. **Nudge-only ingress ("authenticated wakeup, never source of truth"):** The receiver authenticates inbound HTTP requests, optionally extracts a coarse advisory classification via a pluggable SPI, and dispatches idempotent, topic-scoped triggers to registered domain handlers. It never writes domain cache tables directly or trusts webhook bodies as authoritative state. Scheduled jobs remain active as a self-healing reconciliation net.
2. **Dedicated, least-privilege endpoint credentials (`inbound_webhook_endpoints`):** Never reuse Miru `ADMIN` API keys, `miru_session` cookies, or query-string/URL secrets. Each endpoint has an opaque UUIDv4 routing ID, an explicit `allowed_topics` scope, and header-based auth supporting `BEARER_TOKEN`, `HEADER_TOKEN`, and `HMAC_SHA256` (with `±300 s` replay window). Static tokens are stored strictly as one-way SHA-256 hashes (requiring zero `MIRU_ENCRYPTION_KEY`); `HMAC_SHA256` secrets use AES-256-GCM via `CredentialCrypto` (`CredentialPurpose.INBOUND_WEBHOOK_SIGNING_SECRET`) and fail closed when `MIRU_ENCRYPTION_KEY` is unconfigured.
3. **First-class audited `/api/v1` ingress route (`AuthAccess.INBOUND_WEBHOOK` + `followerSafe`):** Mount `POST /api/v1/webhooks/inbound/{endpointId}` with a dedicated route-level authenticator plugin that skips `MiruPrincipal` cookie/API-key resolution, runs credential verification + single-pass `16 KiB` bounded raw-byte capture before the handler executes, enforces authentication even when `AUTH_MODE=NONE`, exempts `/api/v1/webhooks/inbound/*` from `CsrfGuard` (safe because cookies are never accepted), separates pre-auth per-IP throttling from post-auth per-endpoint quotas, and responds immediately (`202 Accepted`, or `200 OK` on `TestPing`).
4. **Starvation-free coalescing & backpressure engine (`InboundTriggerCoordinator`):** Leader-managed `RealtimeLifecycle` engine implementing an explicit `IDLE → SCHEDULED → RUNNING → COOLDOWN` state machine using a **fixed leading-edge batch window** (`2 s`), **post-completion cooldown** (`5 s`), trailing-edge `dirtyWhileRunning` flag (transitioning directly `COOLDOWN → RUNNING` without double-waiting), and deterministic overflow fallback onto topic-global keys.
5. **HA follower-to-leader relay over PostgreSQL `LISTEN/NOTIFY` (`TriggerRelayBus`):** Inbound webhooks hit any replica behind a load balancer. Rather than returning `503 Service Unavailable` (which non-retrying senders drop), followers verify credentials directly against shared PostgreSQL (giving instant cross-replica revocation/rotation with zero cache lag), emit a compact (`< 256 B`) internal trigger via `SELECT pg_notify(...)` on the existing HikariCP pool, and return `202 Accepted` (or `503` if PostgreSQL itself is unreachable). Only the single active leader holds a dedicated `LISTEN` connection (`+1` connection cluster-wide).

---

## 3. Architectural Options & Trade-Offs

### 3.1 Ingestion Semantics

| Option | Description | Decision |
|---|---|---|
| **A: Nudge-only wakeup** | Authenticate, classify intent, enqueue debounced trigger to existing authoritative sync/handler. | **Chosen.** Single source of truth for media-graph matching, actor resolution, deduplication, baseline protection, pruning, and notifications; immune to custom/drifting upstream JSON templates. |
| **B: Direct payload ingestion** | Parse webhook payloads directly into domain tables and emit alerts inline. | **Rejected.** Duplicates domain logic, breaks when senders customize templates or deliver out-of-order/duplicate payloads, and still requires periodic polling for deletes/reconciliation. |

### 3.2 Authentication & Credential Model

| Option | Description | Decision |
|---|---|---|
| **A: Dedicated `inbound_webhook_endpoints` credentials (`BEARER_TOKEN` / `HEADER_TOKEN` / `HMAC_SHA256`)** | Per-endpoint opaque route ID + scoped header credential + `allowed_topics`. | **Chosen.** Strict least privilege; supports both static-header senders (without requiring `MIRU_ENCRYPTION_KEY`) and HMAC-signing senders; independent of `AUTH_MODE=NONE`; per-endpoint rotation and receipt visibility. |
| **B: Reuse Miru `ADMIN` API keys** | Guard receiver with `requireApiKey(MiruRole.ADMIN)`. | **Rejected.** Violates least privilege (a leaked webhook header grants full admin control over Miru) and cannot support HMAC-signed senders. |
| **C: Query-string or secret-in-path token** | Authenticate via `?token=...` or treat the URL path itself as the sole secret. | **Rejected.** Leaks secrets into reverse-proxy logs, load-balancer telemetry, and `Referer` headers; violates `docs/security.md`. |

### 3.3 High Availability (Leader / Follower)

| Option | Description | Decision |
|---|---|---|
| **A: `followerSafe` + PostgreSQL `LISTEN/NOTIFY` relay** | Followers verify auth locally and notify the leader via `pg_notify` with internal metadata only. | **Chosen.** Zero dropped webhooks behind round-robin K8s Services; reuses the proven `PostgresAuthCacheInvalidationBus` pattern; `+1` dedicated connection cluster-wide (leader only); zero pod-to-pod HTTP routing or SSRF surface; zero overhead on single-node SQLite. |
| **B: `leaderOnly` (`503 Service Unavailable`)** | Reject follower-routed webhooks with `503 + Retry-After`. | **Rejected.** Many self-hosted webhook senders do not retry `503` responses, silently dropping nudges whenever a load balancer selects a standby pod. |
| **C: DB-backed queue table polled by leader** | Followers insert queue rows; leader polls every second. | **Rejected.** Unnecessary continuous DB write/delete churn for ephemeral wakeups when scheduled jobs already guarantee eventual consistency across brief leader failovers. |

---

## 4. Technical Design

### 4.1 Request Lifecycle & Data Flow

```text
  External Sender               Driving Edge (:miru-api)                   Services / Runtime
  ───────────────               ────────────────────────                   ──────────────────
  POST /api/v1/webhooks/inbound/{endpointId}
        │
        ├─ 1. SecurityHeaders + RequestLogging (path only; zero headers/body logged)
        ├─ 2. CsrfGuard (exempt for /api/v1/webhooks/inbound/*; no cookie auth exists)
        ├─ 3. Reject non-identity Content-Encoding ──▶ 415 Unsupported Media Type
        ├─ 4. Pre-auth Per-IP Rate Limiter (failure-weighted) ──▶ 429 + Retry-After
        ├─ 5. routeBodyLimit(16 KiB) + single-pass bounded raw byte read ──▶ 413 if exceeded
        ├─ 6. AuthAccess.INBOUND_WEBHOOK plugin + followerSafe:
        │     ├─ Validate UUID format & direct PK lookup in inbound_webhook_endpoints
        │     ├─ Reject duplicate auth/timestamp/signature headers (getAll != 1)
        │     ├─ Constant-time verify (Bearer / Header SHA-256 OR raw-byte HMAC-SHA256)
        │     └─ Any mismatch / unknown ID / disabled / decrypt error ──▶ uniform 401
        │        (also records per-IP auth failure)
        ├─ 7. Post-auth Per-Endpoint Rate Limiter ──▶ 429 + Retry-After
        ▼
  InboundWebhookService.processVerified(...) (:miru-services)
        ├─ 8. Strip secret headers ──▶ Classifier SPI: classify(sanitizedHeaders, rawBody)
        │     ├─ TestPing  ──▶ unconditional receipt write ──▶ 200 OK (no trigger)
        │     ├─ Ignore    ──▶ monotonic throttled receipt ──▶ 202 Accepted (no trigger)
        │     ├─ Trigger   ──▶ intersect(classified.topics, endpoint.allowedTopics)
        │     └─ Fallback  ──▶ endpoint.allowedTopics
        ├─ 9. Monotonic throttled receipt update (<= 1 DB write / 30 s per endpoint)
        └─10. Dispatch InboundWebhookTrigger ──▶ 202 Accepted (non-blocking)
                    │
         ┌──────────┴──────────┐
         │ isLeader == true    │ isLeader == false (PostgreSQL HA)
         ▼                     ▼
  InboundTriggerCoordinator  PostgresTriggerRelayBus
   (in-process, :miru-runtime) └─ SELECT pg_notify('miru_inbound_trigger', <256B JSON)
         │                        (on DB failure ──▶ 503 + Retry-After)
         │                               │
         │                    (leader-only LISTEN connection)
         ├───────────────────────────────┘
         ▼
  Registered InboundWebhookHandler(s) per topic (asynchronous, coalesced)
```

### 4.2 Core SPI & Domain Contracts (`:miru-core`)

Packages owned exclusively by `:miru-core` (zero Ktor, Exposed, or SQL imports):
- `app.hononeko.miru.webhook.inbound` — SPI, classifiers, trigger contracts, relay port.
- `app.hononeko.miru.persistence.model` — `InboundWebhookEndpointRecord` (matching `WebhookPersistenceModels.kt`).
- `app.hononeko.miru.persistence.repository` — `InboundWebhookRepository` port (matching `WebhookTargetRepository.kt`).

```kotlin
enum class InboundWebhookAuthMode(val wireValue: String) {
    BEARER_TOKEN("bearer_token"),
    HEADER_TOKEN("header_token"),
    HMAC_SHA256("hmac_sha256"),
}

/**
 * Coarse domain topic that an inbound endpoint is permitted to nudge.
 * Handlers register against these topics in :miru-app composition.
 */
enum class InboundWebhookTopic(val wireValue: String) {
    MEDIA_REQUESTS("media_requests"),
    REPORTED_ISSUES("reported_issues"),
    // Future: LIBRARY_CATALOG("library_catalog"), USER_ROSTER("user_roster")
}

/**
 * Case-insensitive read-only view of non-sensitive HTTP headers.
 * Constructed by InboundWebhookService after stripping Authorization, Cookie,
 * Proxy-Authorization, X-Api-Key, X-Miru-Signature-256, and the endpoint's authHeaderName.
 */
class InboundWebhookHeaders private constructor(
    private val normalized: Map<String, List<String>>,
) {
    fun first(name: String): String? = normalized[name.lowercase(Locale.ROOT)]?.firstOrNull()
    fun all(name: String): List<String> = normalized[name.lowercase(Locale.ROOT)].orEmpty()
    companion object {
        fun fromSanitized(
            rawHeaders: Map<String, List<String>>,
            extraBlockedHeaderNames: Set<String> = emptySet(),
        ): InboundWebhookHeaders { /* strips sensitive & blocked header names */ }
    }
}

/**
 * Advisory outcome produced by a pluggable classifier after authentication succeeds.
 * Never trusted to bypass `endpoint.allowedTopics` or write domain state directly.
 */
sealed interface InboundWebhookClassification {
    data class TestPing(val eventLabel: String? = null) : InboundWebhookClassification
    data class Ignore(val eventLabel: String? = null) : InboundWebhookClassification
    data class Trigger(
        val topics: Set<InboundWebhookTopic>,
        val eventLabel: String? = null,
    ) : InboundWebhookClassification
    data class FallbackAll(val eventLabel: String? = null) : InboundWebhookClassification
}

/**
 * Pluggable, stateless payload classifier registered by `classifierKey` (e.g. "generic").
 * Must be total (never throw on empty/malformed bodies) and bounded-memory.
 */
interface InboundWebhookClassifier {
    val classifierKey: String

    fun classify(
        headers: InboundWebhookHeaders,
        rawBody: ByteArray,
    ): InboundWebhookClassification
}

/**
 * Normalized, trusted internal wakeup signal passed to the coordinator or HA relay bus.
 * Deliberately excludes raw payloads, headers, and secrets.
 */
data class InboundWebhookTrigger(
    val endpointId: String,
    val topic: InboundWebhookTopic,
    val sourceType: String? = null,
    val sourceInstanceId: String? = null,
    val receivedAtMs: Long,
)

/** Domain-side consumer registered with the coordinator at application startup. */
fun interface InboundWebhookHandler {
    suspend fun handle(trigger: InboundWebhookTrigger): Either<MiruError, Unit>
}

/** Cross-replica relay port (no-op on SQLite; PostgreSQL LISTEN/NOTIFY in HA). */
interface TriggerRelayBus {
    suspend fun publish(trigger: InboundWebhookTrigger): Either<MiruError, Unit>
    fun addTriggerListener(listener: (InboundWebhookTrigger) -> Unit): () -> Unit
}
```

**Design invariants:**
- **Central topic intersection:** `InboundWebhookService` always computes `effectiveTopics = classifiedTopics intersect endpoint.allowedTopics`. A classifier can narrow a trigger or acknowledge a `TestPing`, never escalate beyond the endpoint's granted scope.
- **Secret isolation:** Classifiers receive `InboundWebhookHeaders` with all credential headers stripped; they can never inspect, log, or leak webhook secrets.
- **Total classification & empty-body safety:** Empty bodies (`0 bytes`, no `Content-Type` header), non-JSON bodies, or unrecognized custom JSON templates never cause `415`/`400`/`500` after valid auth; classifiers degrade cleanly to `FallbackAll` (nudging `endpoint.allowedTopics`).
- **Unknown classifier fallback:** If an endpoint references an unregistered `classifierKey`, fall back safely to the built-in `generic` classifier (`FallbackAll`).

### 4.3 Authentication, Signature Verification & Secret Lifecycle

#### Verification Modes

| Mode | Wire Format | Storage in DB | `MIRU_ENCRYPTION_KEY` Required? | Verification Steps |
|---|---|---|---|---|
| `BEARER_TOKEN` | `Authorization: Bearer <secret>` | `secret_hash` (SHA-256 hex), `secret_prefix` | **No** | Require `getAll("Authorization").size == 1`; case-insensitive `Bearer ` scheme; non-blank token; compute `TokenCrypto.sha256Hex(token)`; `MessageDigest.isEqual` on UTF-8/ASCII hash bytes against `secret_hash`. |
| `HEADER_TOKEN` | `<authHeaderName>: <secret>` | `secret_hash` (SHA-256 hex), `secret_prefix`, `auth_header_name` | **No** | Require `getAll(authHeaderName).size == 1`; non-blank token; compute `TokenCrypto.sha256Hex(token)`; `MessageDigest.isEqual` against `secret_hash`. |
| `HMAC_SHA256` | `X-Miru-Timestamp: <epochSeconds>` + `X-Miru-Signature-256: sha256=<64-hex>` | `encrypted_secret` (AES-256-GCM `v2:` via `CredentialPurpose.INBOUND_WEBHOOK_SIGNING_SECRET`, AAD = `endpoint.id`), `secret_prefix` | **Yes** (`>= 32` chars) | Require single values for both headers; parse `X-Miru-Timestamp` strictly matching `^[0-9]{1,12}$` as Unix epoch **seconds** within `abs(nowSec - ts) <= 300`; parse `sha256=` prefix and decode exactly 64 hex chars into 32 bytes; decrypt secret; compute raw-byte `HMAC-SHA256(secret, "$ts.".toByteArray(US_ASCII) + rawBodyBytes)` (**never** decode `rawBodyBytes` to `String`); `MessageDigest.isEqual(expected32Bytes, provided32Bytes)`. |

#### Secret Generation, Rotation & `MIRU_ENCRYPTION_KEY` Semantics
- **Format:** `miru_wh_<43-char base64url>` (`32` CSPRNG bytes via `TokenCrypto.generateToken(32)`), `secret_prefix = rawSecret.take(12)`.
- **One-time reveal:** Plaintext secret is returned **only** in `201 Created` (`POST /api/v1/admin/webhooks/inbound`) and `200 OK` (`POST /api/v1/admin/webhooks/inbound/{id}/rotate-secret`). Subsequent `GET` responses expose only `secretPrefix` and `hasSecret`. Domain models holding plaintext secrets redact them in `toString()`.
- **Immediate transactional rotation:** Matches `ApiKeyService.rotateApiKey` (atomic single-transaction cutover; because incoming verification reads directly from the DB PK, rotation/disablement/deletion takes effect immediately across all HA replicas with zero cache lag).
- **Optional `MIRU_ENCRYPTION_KEY` parity:**
  - `GET /api/v1/admin/webhooks/inbound` includes `encryptionKeyConfigured: Boolean` (matching `WebhookListResponse` and `SeerrIntegrationStatusResponse`).
  - Creating or rotating an `HMAC_SHA256` endpoint when `MIRU_ENCRYPTION_KEY` is missing or `< 32` chars fails closed with `400 ValidationError` (matching `WebhookService`).
  - If `MIRU_ENCRYPTION_KEY` is later removed or changed and decrypting an `HMAC_SHA256` endpoint fails at verify time, the receiver logs an operator-visible `ERROR` (redacted), increments `outcome="decrypt_error"`, and returns the uniform `401 Unauthorized` externally (preserving non-enumeration).
- **Reserved header blocklist for `HEADER_TOKEN`:** Normalize `authHeaderName` to lowercase ASCII (`^[a-z0-9-]{3,64}$`) and reject `authorization`, `cookie`, `host`, `content-type`, `content-length`, `content-encoding`, `transfer-encoding`, `origin`, `referer`, `forwarded`, `proxy-authorization`, `x-forwarded-*`, `x-real-ip`, `x-api-key`, and `x-miru-*`.
- **Anti-enumeration:** Invalid UUID, unknown `endpointId`, `enabled == false`, missing/duplicate headers, bad token/signature, expired timestamp, or decrypt failure all return the exact same RFC 7807 `401 Unauthorized` (`"Invalid webhook credentials"`).

### 4.4 Persistence Schema (`inbound_webhook_endpoints`)

Dual-DB SQLite + PostgreSQL Flyway migration (additive, expand/contract safe):

| Column | SQLite / PostgreSQL Type | Constraints & Notes |
|---|---|---|
| `id` | `TEXT` / `VARCHAR(36)` | `PRIMARY KEY` (UUIDv4, also `CredentialCrypto` AEAD `recordId`) |
| `name` | `TEXT` / `VARCHAR(120)` | `NOT NULL` |
| `classifier_key` | `TEXT` / `VARCHAR(32)` | `NOT NULL DEFAULT 'generic'` |
| `source_type` | `TEXT` / `VARCHAR(32)` | Nullable; optional canonical source type binding |
| `source_instance_id` | `TEXT` / `VARCHAR(128)` | Nullable; optional canonical source instance binding |
| `allowed_topics` | `TEXT` / `VARCHAR(256)` | `NOT NULL`; sorted, deduplicated comma-separated wire values |
| `auth_mode` | `TEXT` / `VARCHAR(32)` | `NOT NULL` (`bearer_token`, `header_token`, `hmac_sha256`) |
| `auth_header_name` | `TEXT` / `VARCHAR(64)` | Nullable; lowercase normalized; non-null iff `auth_mode = 'header_token'` |
| `secret_hash` | `TEXT` / `VARCHAR(64)` | Nullable; non-null iff `auth_mode IN ('bearer_token', 'header_token')` |
| `encrypted_secret` | `TEXT` / `TEXT` | Nullable; non-null iff `auth_mode = 'hmac_sha256'` |
| `secret_prefix` | `TEXT` / `VARCHAR(16)` | `NOT NULL` |
| `enabled` | `INTEGER` / `BOOLEAN` | `NOT NULL DEFAULT 1 / TRUE` |
| `last_received_at_ms` | `INTEGER` / `BIGINT` | Nullable |
| `last_event_label` | `TEXT` / `VARCHAR(64)` | Nullable; allowlisted/sanitized short classifier label |
| `created_at_ms` | `INTEGER` / `BIGINT` | `NOT NULL` |
| `updated_at_ms` | `INTEGER` / `BIGINT` | `NOT NULL` |

**Table constraints & indexes:**
- `CHECK` enforcing exact credential parity by `auth_mode`:
  - `bearer_token`: `secret_hash IS NOT NULL AND encrypted_secret IS NULL AND auth_header_name IS NULL`
  - `header_token`: `secret_hash IS NOT NULL AND encrypted_secret IS NULL AND auth_header_name IS NOT NULL`
  - `hmac_sha256`: `encrypted_secret IS NOT NULL AND secret_hash IS NULL AND auth_header_name IS NULL`
- `CHECK` enforcing atomic source binding: `(source_type IS NULL AND source_instance_id IS NULL) OR (source_type IS NOT NULL AND source_instance_id IS NOT NULL)` (prevents half-bound rows).
- Secondary index `idx_inbound_webhook_endpoints_source` on `(source_type, source_instance_id)` for transactional cleanup when a bound integration or media server is deleted.
- Direct PK reads via `ExposedInboundWebhookRepository` (`app.hononeko.miru.persistence.exposed`, Lane 1 Exposed DSL, shared SQLite + PostgreSQL Kotest contract spec).

### 4.5 HTTP Contract, Auth Audit & Middleware Integration (`:miru-api`)

#### Route Inventory

| Method & Path | Auth Policy | Leadership Policy | Body Limit | Responses |
|---|---|---|---|---|
| `POST /api/v1/webhooks/inbound/{endpointId}` | `AuthAccess.INBOUND_WEBHOOK` | `followerSafe` | `16 KiB` | `200` (`TestPing`), `202` (accepted/ignored), `401`, `413`, `415`, `429`, `503` (DB/relay failure) |
| `GET /api/v1/admin/webhooks/inbound` | `requireAdmin` | Read-only | — | `200` (includes `encryptionKeyConfigured` & relative `receiverPath`, never `Host`-derived absolute URLs) |
| `POST /api/v1/admin/webhooks/inbound` | `requireAdmin` | `leaderOnly` | `64 KiB` (default) | `201` (with one-time `secret` & `receiverPath`), `400`, `409`, `503` |
| `PATCH /api/v1/admin/webhooks/inbound/{id}` | `requireAdmin` | `leaderOnly` | `64 KiB` (default) | `200`, `400`, `404`, `503` |
| `POST /api/v1/admin/webhooks/inbound/{id}/rotate-secret` | `requireAdmin` | `leaderOnly` | `64 KiB` (default) | `200` (with one-time `secret`), `400`, `404`, `503` |
| `DELETE /api/v1/admin/webhooks/inbound/{id}` | `requireAdmin` | `leaderOnly` | — | `204`, `404`, `503` |

*Host-header safety:* Admin APIs return relative `receiverPath = "/api/v1/webhooks/inbound/{id}"` rather than building absolute URLs from spoofable `Host` / `X-Forwarded-Host` headers; the web UI composes `new URL(receiverPath, window.location.origin)`.

#### Middleware & Policy Interactions
1. **`AuthMiddleware.kt` & `RouteAuthPolicyAudit.kt` (Critical integration detail):**
   - `MiruAuthPlugin` currently runs `MiruPrincipal` resolution whenever `policy.access != AuthAccess.PUBLIC`. Adding `AuthAccess.INBOUND_WEBHOOK` **must** add an explicit branch in `MiruAuthPlugin` so it **skips** `authService` cookie/API-key principal lookup (never reading `miru_session` and never relaxing under `AUTH_MODE=NONE`).
   - Instead, `Route.inboundWebhookApi(verifier, rateLimiter, trustProxyHeaders) { ... }` installs a dedicated route-scoped verifier plugin that:
     1. Rejects non-empty/non-`identity` `Content-Encoding` with `415 Unsupported Media Type` (prevents compression-bomb attacks if request decompression is ever added).
     2. Checks the pre-auth per-IP rate limiter **before** allocating body bytes.
     3. Reads bounded raw bytes (`<= 16 KiB`) in a single pass directly from `call.receiveChannel()` (bypassing `ContentNegotiation` so empty bodies and arbitrary `Content-Type` headers work cleanly, and enforcing the byte cap even on chunked requests without `Content-Length`).
     4. Authenticates `{endpointId}` + headers + raw bytes via `InboundWebhookService.authenticate(...)`, recording per-IP failures on mismatch and responding `401`.
     5. Checks the post-auth per-endpoint rate limiter (`429 + Retry-After`).
     6. Stores `VerifiedInboundWebhookRequest(endpoint, sanitizedHeaders, rawBody, receivedAtMs)` in `call.attributes[VerifiedInboundWebhookKey]`.
   - Because verification happens in the route plugin before the leaf handler runs, it is structurally impossible for an `inboundWebhookApi` handler to forget authentication, and `verifyApiRouteAuthPolicies(application)` audits `AuthAccess.INBOUND_WEBHOOK` fail-closed at startup.
2. **`CsrfGuard.kt`:** Exempt paths whose canonicalized segments start with `["api", "v1", "webhooks", "inbound"]` in `shouldEnforceCsrf(call)` so `HEADER_TOKEN` and `HMAC_SHA256` callers are never blocked by browser `Origin`/`Referer` checks. Because `AuthAccess.INBOUND_WEBHOOK` never accepts cookies, there is no ambient browser credential to forge.
3. **Two-Tier Rate Limiting (`InboundWebhookRateLimiter`):** Dedicated bounded LRU fixed-window limiter (isolated from `AuthRateLimiter` and `AdminProbeRateLimiter`):
   - **Pre-auth per-IP gate** (keyed via `resolveAuthClientIp(call, trustProxyHeaders)`): generous overall request cap (e.g., `600 req / min`) + tight **failed-auth** cap (e.g., `30 failures / min`). This stops brute-force scanning without false-positive `429`s when multiple legitimate upstreams share a reverse proxy/NAT IP, and guarantees an external attacker cannot exhaust a valid endpoint's quota by sending bogus secrets.
   - **Post-auth per-endpoint gate** (runs **only after** constant-time secret verification succeeds): e.g., `120 req / min` per `endpointId` to contain runaway authenticated senders.

### 4.6 Coalescing & Backpressure Engine (`InboundTriggerCoordinator`, `:miru-runtime`)

Each trigger maps to a coalescing key:

```kotlin
data class TriggerCoalescingKey(
    val topic: InboundWebhookTopic,
    val sourceType: String? = null,
    val sourceInstanceId: String? = null,
)
```

Per-key state machine protected by a lightweight `Mutex` (never held across handler execution):

```text
                submit()                        fixed debounce timer fires
   ┌────────┐ ───────────▶ ┌───────────┐ ─────────────────────────────────▶ ┌─────────┐
   │  IDLE  │              │ SCHEDULED │                                    │ RUNNING │
   └────────┘              └───────────┘                                    └─────────┘
       ▲                     │ (extra submit() absorbed                       │  ▲  │
       │                     │  without resetting timer;                      │  │  │ submit() sets
       │                     │  prevents starvation)                          │  │  │ dirty = true
       │                                                                      │  │  ▼
       │  cooldown expires && dirty == false            run completes         │  │
       └────────────────────────────────────────────── ┌──────────┐ ◀─────────┘  │
                                                       │ COOLDOWN │              │
                                                       └──────────┘ ─────────────┘
                                                        │ (submit()   cooldown expires
                                                        │  sets       && dirty == true
                                                        │  dirty=true) (direct re-run,
                                                        ▼               no double-wait)
```

#### Behavioral Guarantees
- **Fixed leading-edge batch window (`debounceDelay = 2.seconds`):** Entering `SCHEDULED` sets a non-resetting timer `2 s` out. Additional triggers during those `2 s` are absorbed (`coalesced`) without extending the timer — eliminating debounce starvation under continuous trickles.
- **Post-completion cooldown (`minCooldown = 5.seconds`):** Measured from handler completion (not start) so slow or degraded upstreams always receive a quiet recovery window between consecutive runs.
- **Trailing-edge completeness (`dirtyWhileRunning` + `dirtyDuringCooldown`):** Any trigger arriving during `RUNNING` or `COOLDOWN` sets `dirty = true`. When `COOLDOWN` expires with `dirty == true`, the key transitions **directly to `RUNNING`** (zero double-wait through `SCHEDULED`), guaranteeing at least one execution starts *after* the latest accepted trigger without concurrent overlap or `409 Conflict` errors.
- **Deterministic overflow fallback (`maxTrackedKeys = 512`):** `IDLE` keys are pruned immediately when `COOLDOWN` ends with `dirty == false`. If the map is at capacity for a new scoped key `(topic, sourceType, sourceInstanceId)`, the coordinator falls back to the topic-global key `(topic, null, null)` (bounded by `InboundWebhookTopic.entries.size`) and increments `outcome="overflow_fallback"` — guaranteeing strictly bounded memory with zero dropped nudges.
- **Topic isolation:** Handlers execute asynchronously on an owned `SupervisorJob` coroutine scope bounded by a concurrency semaphore (`maxConcurrentHandlers = 4`), so a slow handler on one topic never starves another.
- **Handler error isolation:** Handler `Either.Left` or unexpected throwables (excluding `CancellationException`) are logged, recorded in metrics, and still transition cleanly into `COOLDOWN` so failing upstreams cannot tight-loop.

### 4.7 High Availability Follower Relay (`PostgresTriggerRelayBus`, `:miru-persistence`)

Mirrors `PostgresAuthCacheInvalidationBus` (`:miru-persistence/persistence/auth`) and `SqlDialectOps.notifyAuthInvalidation`:

1. **Leader-only `LISTEN` connection:** Only the active leader runs `LISTEN miru_inbound_trigger` on a dedicated direct-JDBC connection (exponential reconnect backoff + periodic `SELECT 1` keepalive). Standby followers do **not** open a `LISTEN` connection — adding at most **`+1` PostgreSQL connection cluster-wide**.
2. **Follower `publish()` via HikariCP:** When `!leadershipState.isLeader`, `InboundWebhookService` invokes `triggerRelayBus.publish(trigger)`, which executes `SELECT pg_notify('miru_inbound_trigger', ?)` on the existing HikariCP pool (short auto-commit/read-only JDBC statement draining the result set, matching `SqlDialectOps`). If `publish()` fails (PostgreSQL unavailable), return RFC 7807 `503 Service Unavailable` + `Retry-After` rather than falsely acknowledging `202 Accepted`.
3. **Relay payload (strictly internal, `< 256 bytes`):**
   ```json
   {"endpointId":"...","topic":"media_requests","sourceType":"seerr","sourceInstanceId":"default","receivedAtMs":1798550000000}
   ```
   Raw external payloads, headers, and secrets are **never** sent over PostgreSQL `NOTIFY` (and payload stays well below PostgreSQL's `8000 B` `NOTIFY` cap).
4. **Strict leadership lifecycle ordering (`Application.kt` / `CoreRuntime`):**
   - **On leader acquire:** Start `InboundTriggerCoordinator` **first**, then start `PostgresTriggerRelayBus` listener (no relayed trigger arrives before the coordinator is ready).
   - **On leader step-down / shutdown:** Stop `PostgresTriggerRelayBus` listener **first** (stop accepting relayed triggers), then stop `InboundTriggerCoordinator` (cancel timers & drain in-flight handlers within shutdown budget) before releasing the PostgreSQL advisory lock.
5. **SQLite / single-node:** `TriggerRelayBus.Noop` is wired; `leadershipState.isLeader` is always `true`, so every trigger routes directly in-process.
6. **Failover gap semantics:** `pg_notify` is ephemeral during the brief window while leadership is transferring (no active listener). Because the receiver is nudge-only, scheduled sync jobs guarantee eventual consistency without needing a durable message broker.

### 4.8 Monotonic Receipt Telemetry Without Write Amplification

- **`TestPing`:** Persist `(last_received_at_ms = now, last_event_label = sanitizedLabel)` unconditionally before returning `200 OK` so admin test actions appear immediately.
- **Regular triggers / `Ignore`:** Guard DB writes with an in-memory per-endpoint `30 s` throttle **and** a monotonic conditional SQL `UPDATE`:
  ```sql
  UPDATE inbound_webhook_endpoints
  SET last_received_at_ms = ?, last_event_label = ?
  WHERE id = ? AND (last_received_at_ms IS NULL OR last_received_at_ms < ?)
  ```
  This prevents write amplification during bursts and guarantees concurrent multi-replica follower updates can never regress `last_received_at_ms` backwards under clock skew. Telemetry DB failures are logged at `WARN` and never fail a `202 Accepted` trigger response.

### 4.9 Observability (Bounded-Cardinality Prometheus Metrics)

Registered in `MiruMetricsService` (`MiruMetricNames.kt`, mirrored in `docs/grafana/miru-dashboard.json` and `charts/miru/files/miru-dashboard.json` if dashboard panels are added):

- `miru_inbound_webhook_requests_total{classifier, outcome}`
  - `classifier`: registered classifier key or `"unknown"` (never raw input or `endpointId`).
  - `outcome`: `"accepted"`, `"test_ping"`, `"ignored"`, `"unauthorized"`, `"decrypt_error"`, `"rate_limited"`, `"payload_too_large"`, `"unsupported_encoding"`, `"relayed"`, `"relay_failed"`.
- `miru_inbound_trigger_executions_total{topic, outcome}`
  - `topic`: `InboundWebhookTopic.wireValue`.
  - `outcome`: `"succeeded"`, `"failed"`, `"coalesced"`, `"overflow_fallback"`, `"dropped_no_handler"`.
- `miru_inbound_trigger_duration_seconds{topic}` (histogram of handler execution time).

---

## 5. Hexagonal Module & Konsist Invariants

Miru enforces **zero split packages** across all 10 Gradle modules (`ALLOWED_SPLIT_PACKAGES = emptyMap()` in `ArchitectureBoundaryTest.kt`). Package placement strictly preserves disjoint module ownership:

| Gradle Module | Owned Package(s) | Key Types |
|---|---|---|
| `:miru-core` | `webhook.inbound`, `persistence.model`, `persistence.repository`, `auth` | SPI (`InboundWebhookClassifier`, `InboundWebhookHandler`, `TriggerRelayBus`, `InboundWebhookHeaders`), `InboundWebhookEndpointRecord`, `InboundWebhookRepository`, `CredentialPurpose.INBOUND_WEBHOOK_SIGNING_SECRET` |
| `:miru-runtime` | `webhook.inbound.engine` | `InboundTriggerCoordinator` (`RealtimeLifecycle`) |
| `:miru-services` | `service` | `InboundWebhookService`, `InboundWebhookRateLimiter`, `GenericInboundWebhookClassifier` |
| `:miru-persistence` | `persistence.table`, `persistence.exposed`, `persistence.webhook` | `InboundWebhookEndpointsTable`, `ExposedInboundWebhookRepository`, `PostgresTriggerRelayBus` |
| `:miru-api` | `http`, `http.auth` | `InboundWebhookRoutes.kt`, `InboundWebhookDtos.kt`, `AuthAccess.INBOUND_WEBHOOK`, `CsrfGuard.kt` exemption, `openapi.yaml` |
| `:miru-app` | `runtime`, `metrics` | Composition wiring, leader lifecycle ordering, Prometheus meter binder |

Add the following Konsist assertions to [`ArchitectureBoundaryTest.kt`](../../miru-app/src/test/kotlin/app/hononeko/miru/ArchitectureBoundaryTest.kt):
1. **`:miru-core` (`webhook.inbound..`)** has zero `io.ktor`, `org.jetbrains.exposed`, `java.sql`, `persistence.table`, `persistence.exposed`, `http`, `service`, `runtime`, `analytics`, or concrete vendor (`integration.seerr`, `adapter.silo`, etc.) imports.
2. **`:miru-runtime` (`webhook.inbound.engine..`)** depends only on `:miru-core` (`webhook.inbound`, `domain`, `adapter.RealtimeLifecycle`) and Kotlin coroutines — zero Ktor, Exposed, SQL, or vendor imports.
3. **`:miru-api` (`http/InboundWebhookRoutes.kt`)** delegates strictly to `InboundWebhookService` (`:miru-services`) and never imports `InboundWebhookRepository`, `InboundTriggerCoordinator`, `PostgresTriggerRelayBus`, or vendor classifiers.
4. **`:miru-persistence` (`persistence.webhook..`)** isolates direct JDBC `LISTEN/NOTIFY` behind `:miru-core`'s `TriggerRelayBus` port.

---

## 6. Receiver Implementation Slices (Before Vendor Integrations)

The receiver subsystem ships in two self-contained slices before wiring any vendor-specific classifiers or onboarding UIs:

1. **Slice 1 — Core Receiver Platform (Single-Node + Full Security & Coalescing):**
   - `:miru-core` SPI & models (`webhook.inbound.*`, `InboundWebhookEndpointRecord`, `InboundWebhookRepository`, `CredentialPurpose.INBOUND_WEBHOOK_SIGNING_SECRET`).
   - `:miru-persistence` dual-DB Flyway migration (`inbound_webhook_endpoints`) + `ExposedInboundWebhookRepository` + SQLite/PostgreSQL contract spec.
   - `:miru-runtime` `InboundTriggerCoordinator` + deterministic virtual-time Kotest suite covering all state transitions (`SCHEDULED`, `RUNNING`, `COOLDOWN`, `dirty`, overflow fallback, shutdown drain).
   - `:miru-services` `InboundWebhookService` (all 3 auth modes, raw-byte HMAC, duplicate-header rejection, optional `MIRU_ENCRYPTION_KEY` handling, `GenericInboundWebhookClassifier`, two-tier `InboundWebhookRateLimiter`, monotonic receipt telemetry).
   - `:miru-api` `AuthAccess.INBOUND_WEBHOOK` + route verifier plugin + `InboundWebhookRoutes.kt` + `CsrfGuard` exemption + `openapi.yaml` + `RouteAuthPolicyTest` / `OpenApiRouteParityTest`.
   - `:miru-app` wiring, bounded Prometheus metrics, and `ArchitectureBoundaryTest.kt` Konsist rules.
2. **Slice 2 — PostgreSQL HA Relay & Generic Admin UI:**
   - `:miru-persistence` `PostgresTriggerRelayBus` (`LISTEN/NOTIFY`) + PostgreSQL Testcontainers relay/failover integration tests + leader acquire/step-down lifecycle ordering.
   - `web/`: generic **Admin → Webhooks → Inbound** management UI (create/edit/enable/rotate/delete endpoints, copyable URL built from `receiverPath`, one-time secret reveal, `encryptionKeyConfigured` guard for `HMAC_SHA256`, live receipt status).

*Vendor integrations (e.g., Seerr classifier + Settings shortcut, targeted `syncSource(...)`, Silo native WS channels, or future *arr triggers) then plug into `InboundWebhookClassifier` / `InboundWebhookHandler` with zero changes to receiver core, auth, rate limiting, coalescing, or HA relay.*

---

## 7. Consequences & Revisit Triggers

### Consequences
- **Clean separation of concerns:** Transport security, auth, rate limiting, coalescing, and HA relay are solved once in a provider-agnostic receiver subsystem; future integrations only contribute a stateless `InboundWebhookClassifier` and/or `InboundWebhookHandler`.
- **Predictable latency & bounded load:** Valid webhooks return in `< 20 ms`, coalesce storms without starvation, protect degraded upstreams with post-completion cooldowns, and cut end-to-end notification latency from minutes to ~2–3 seconds once handlers are wired.
- **Zero security regressions:** Dedicated least-privilege credentials, startup-audited auth & leadership policies, constant-time non-enumerable verification, raw-byte HMAC, secret-stripped classifiers, and two-tier rate limits protect exposed instances even under `AUTH_MODE=NONE`.

### When to Revisit This Decision
1. **Zero-downtime secret rotation:** If automated external secret managers require overlapping credentials during rotation, add nullable `previous_secret_hash` / `previous_encrypted_secret` + `previous_secret_expires_at_ms` grace columns (additive migration) without changing the wire protocol.
2. **High-throughput webhook ingress (`> 100 req/s`):** Add a bounded in-memory `InboundWebhookEndpoint` lookup cache invalidated across HA replicas via `AuthCacheInvalidationBus` (matching `BoundedPrincipalCache`) to eliminate per-request PK reads.
3. **Push-only upstreams without a poll API:** If Miru ever integrates a source that cannot be re-queried after a nudge, introduce a separate schema-validated durable event-ingestion pipeline rather than relaxing the nudge-only contract of this receiver.
4. **Vendor-specific HMAC header formats:** If a major upstream mandates its own signature header/payload signing format (e.g., `X-Hub-Signature-256` without a timestamp header), extend `InboundWebhookAuthMode` with an explicit `HmacSignatureScheme` parameter rather than adding ad-hoc header fallbacks.
