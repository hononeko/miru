# Design Document: Per-Media-User Tracking Ignore (MRU-319)

> **Status:** Implemented  
> **Ticket:** `MRU-319` (related spike: `MRU-318` for Dispatcharr user profiles & stream attribution)  
> **Target Modules:** `:miru-core`, `:miru-persistence`, `:miru-analytics`, `:miru-api`, `:miru-app`, `web/`

---

## 1. Context, Goals & Non-Goals

### Context
Automated and service accounts on media servers—such as a Dispatcharr stream-probing user hitting every channel stream to rank stream quality—pollute Miru's Live Activity dashboard, `playback_history`, and **"Top Watched"** analytics. Across Plex, Jellyfin, Silo, Navidrome, OpenSubsonic, and Dispatcharr, admins need a consistent, granular way to stop Miru from tracking specific media-server users (bots, probe users, test accounts, or one server profile of a multi-server viewer) without disrupting Miru login accounts or cross-server viewer linking.

### Goals
1. **Per-media-user tracking opt-out (`users.tracking_ignored`):** Exclude individual media-server user profiles from live tracking without breaking the 1:1 per-server linking invariant in `auth_account_media_users` or conflating tracking ignore with Miru login status or upstream server removal.
2. **Purely forward-looking ingestion drop:** Stop tracking at the live ingestion boundary (`IgnoredUserSessionFilter` + `SessionStateEngine` defense-in-depth). Never purge historical `playback_history`, never rebuild Rollups v3, and never invalidate `StatsResultCache`.
3. **Immediate, race-safe mid-stream eviction:** Turning tracking off while a user is streaming clears `active_sessions` and Live Activity cards immediately without finalizing a `playback_history` row or emitting a spurious `playback.stopped` webhook.
4. **Transparent guardrails exemption:** Because ignored sessions never enter `SessionStateEngine`, stream guardrails do not evaluate them; the admin UI makes this explicit both at toggle confirmation time and on `/admin#guardrails`.
5. **Extensible ignore policy (`SessionIgnorePolicy`):** Isolate matching behind a small interface so future client/IP/User-Agent rules (e.g., anonymous Dispatcharr clients discovered in `MRU-318`) plug in cleanly without rewriting the session pipeline.

### Explicit Non-Goals
- Purging or retroactively hiding existing `playback_history` rows or rebuilding Rollups v3.
- Filtering manual Tautulli, Tracearr, or native media-server historical imports.
- Suppressing non-playback user-roster webhooks (`user.added`, `user.access_revoked`).
- UI/config rules for anonymous/unattributed clients on servers with `supportsUserIdentity = false` (deferred to `MRU-318` follow-up via `SessionIgnorePolicy`).
- Altering `auth_accounts.disabled` or `users.deactivated_at_ms` semantics.

---

## 2. User Lifecycle & Orthogonal State Axes

Miru deliberately separates **three orthogonal user axes** so login access, upstream media-server membership, and live playback tracking never collide in storage, APIs, or UI badges:

| Axis | Storage Column(s) | Owner / Trigger | UI Terminology | Effect |
|---|---|---|---|---|
| **1. Miru Account Lifecycle** | `auth_accounts.auth_provider`, `auth_accounts.disabled` | Miru Admin (`LOCAL` / `OIDC` / `UNCLAIMED` / `NONE`) | `Unclaimed` (neutral), `Disabled` (danger), `Admin`/`User` role | Controls Miru login/sessions/API keys and cross-server viewer identity (`auth_account_media_users`). Per `MRU-156`, `UNCLAIMED` always persists `disabled = true` as a fail-closed non-authenticable invariant. |
| **2. Upstream Server Access** | `users.deactivated_at_ms` | Upstream media server (`MediaUserSyncService` complete roster sync) | Hidden from `/users` unless linked; shown as deactivated in history | Reflects whether the media user still has access to their media server. Re-inviting upstream clears `deactivated_at_ms`. |
| **3. Live Tracking State (NEW)** | `users.tracking_ignored` | Miru Admin (`PUT /api/v1/users/{id}/tracking`) | `Tracking Off` / `Ignored` (distinct from `Unclaimed` and `Disabled`) | Drops live playback sessions ahead of `SessionStateEngine` (no Live Activity, history, stats, playback webhooks, live metrics, or guardrails). Preserved across upstream syncs. |

### User Lifecycle & State Diagram

```mermaid
flowchart TD
    subgraph AccountAxis["1. Miru Account Lifecycle (auth_accounts)"]
        direction LR
        NoAccount["No Miru Account (Unlinked Media User)"]
        Unclaimed["Unclaimed Profile (auth_provider=UNCLAIMED, disabled=true)"]
        ActiveLogin["Active Login Account (LOCAL or OIDC, disabled=false)"]
        DisabledLogin["Login Disabled (LOCAL or OIDC, disabled=true)"]
        NoAuthAdmin["No-Auth Admin (AUTH_MODE=NONE)"]

        NoAccount -->|"Create Unclaimed Profile"| Unclaimed
        NoAccount -->|"Create Account / Link"| ActiveLogin
        Unclaimed -->|"Activate as LOCAL"| ActiveLogin
        Unclaimed -->|"Merge into Account"| ActiveLogin
        Unclaimed -->|"Delete Profile"| NoAccount
        ActiveLogin <-->|"Admin disable / enable login"| DisabledLogin
        NoAuthAdmin -->|"Promote on AUTH_MODE change"| ActiveLogin
    end

    subgraph LinkLayer["Cross-Server Viewer Link (auth_account_media_users, max 1 per server)"]
        Link(("1 Account : N Server Profiles"))
    end

    subgraph UpstreamAxis["2. Upstream Server Roster (users.deactivated_at_ms)"]
        direction LR
        UpstreamActive["Active on Server (deactivated_at_ms = NULL)"]
        UpstreamRevoked["Revoked Upstream (deactivated_at_ms != NULL)"]

        UpstreamActive -->|"Removed from complete roster"| UpstreamRevoked
        UpstreamRevoked -->|"Re-added to roster or streams"| UpstreamActive
    end

    subgraph TrackingAxis["3. Live Tracking State (users.tracking_ignored)"]
        direction LR
        Tracked["Tracking On (tracking_ignored = false)"]
        Ignored["Tracking Off / Ignored (tracking_ignored = true)"]

        Tracked -->|"Admin confirms Ignore (evicts live streams, keeps history)"| Ignored
        Ignored -->|"Admin resumes Tracking (clears suppressed WS keys)"| Tracked
    end

    AccountAxis --- LinkLayer
    LinkLayer --- UpstreamAxis
    UpstreamAxis -. "orthogonal per-server flag" .-> TrackingAxis
```

### Detailed State Matrix (Media-Server Profile)

```mermaid
stateDiagram-v2
    [*] --> Tracked_Active : Synced from roster or first stream

    state "Upstream Active (deactivated_at_ms = NULL)" as ActiveGroup {
        Tracked_Active : Tracking On (tracking_ignored = false)
        Ignored_Active : Tracking Off (tracking_ignored = true)

        Tracked_Active --> Ignored_Active : PUT /tracking {true} (evict active_sessions, suppress stop webhook)
        Ignored_Active --> Tracked_Active : PUT /tracking {false} (clear suppressedKeys, resume on next tick/poll)
    }

    state "Upstream Revoked (deactivated_at_ms != NULL)" as RevokedGroup {
        Tracked_Revoked : Tracking On + Revoked
        Ignored_Revoked : Tracking Off + Revoked
    }

    Tracked_Active --> Tracked_Revoked : Removed from upstream roster (hidden unless linked)
    Tracked_Revoked --> Tracked_Active : Re-invited upstream

    Ignored_Active --> Ignored_Revoked : Removed from upstream roster (flag preserved; hidden unless linked)
    Ignored_Revoked --> Ignored_Active : Re-invited upstream (stays ignored, never leaks stats)

    Tracked_Revoked --> Ignored_Revoked : Allowed only if linked to Miru account
    Ignored_Revoked --> Tracked_Revoked : Allowed only if linked to Miru account
```

---

## 3. Live Ingestion Pipeline & Mid-Stream Eviction

### Filter Chain Placement

`IgnoredUserSessionFilter` sits **between `FeatureGatedSessionFilter` and `ExcludedLibrarySessionFilter`** inside `ServerInstanceRuntime`:

```mermaid
flowchart LR
    Adapter["MediaServerAdapter / SessionReconciler"]
    FG["FeatureGatedSessionFilter (music / live_tv policy)"]
    IU["IgnoredUserSessionFilter (SessionIgnorePolicy + suppressedKeys)"]
    EL["ExcludedLibrarySessionFilter (section cache / upstream lookup)"]
    SSEEngine["SessionStateEngine (defense-in-depth trackingIgnored guard)"]

    Adapter --> FG --> IU --> EL --> SSEEngine
    IU -. "drop ignored snapshots & absorb WS PlayingEvent ticks" .-> Dropped["Dropped (zero DB/upstream section lookups)"]

    SSEEngine --> ActiveDB["active_sessions + LiveActiveSessionRepository"]
    SSEEngine --> History["playback_history + Rollups v3"]
    SSEEngine --> Events["SessionEvent bus"]
    Events --> LiveSSE["SSE /api/v1/streams/events"]
    Events --> Guardrails["StreamGuardrailRunner"]
    Events --> Webhooks["SessionWebhookSource"]
    Events --> Metrics["LiveStreamMetricsBinder"]
```

Why place `IgnoredUserSessionFilter` **ahead** of `ExcludedLibrarySessionFilter`?
- For servers whose session payload omits `librarySectionId` (Jellyfin, Silo), `ExcludedLibrarySessionFilter` queries `media_items_cache` and can fall back to an upstream HTTP `fetchMediaSectionKey(ratingKey)` call.
- Dropping ignored users (e.g., a probe bot cycling through hundreds of channels/items) before `ExcludedLibrarySessionFilter` avoids wasted DB and upstream HTTP traffic completely.

### `SessionIgnorePolicy` & Plex `LocalOwnerPolicy` Fallback
- Interface in `:miru-core` (`app.hononeko.miru.session`):
  - `suspend fun hasActiveRules(serverId: String): Boolean` — fast-path check; when `false`, `IgnoredUserSessionFilter.onSnapshots` passes straight through with zero per-snapshot allocations.
  - `suspend fun shouldIgnore(serverId: String, snapshot: ActiveStreamSnapshot): Boolean`
- Default `UserTrackingIgnorePolicy`:
  - Backed by `TrackingIgnoredUsersSnapshot` (leader-scoped `ReferenceTableSnapshot` caching **only** `findAllTrackingIgnored()` `UserRecord` rows—never the full `users` table).
  - Matches `snapshot.viewer.storageExternalId` against ignored entries for `serverId`.
  - When `localOwnerPolicy?.isPlaceholder(externalId) == true` (e.g. Plex local owner ID `"1"` during a `plex.tv` outage), resolves against ignored entries via `localOwnerPolicy.findFallbackOwner(...)` so an ignored Plex admin cannot silently fail open.

### WebSocket Tick Absorption & Re-Enable
- Mirrors `FeatureGatedSessionFilter`:
  - Tracks currently suppressed `(sessionKey, ratingKey)` pairs in `suppressedKeys`.
  - `tryApplyPlayingEvent` absorbs matching WS `PlayingEvent` ticks while ignored so probe/bot playback does not trigger continuous `/status/sessions` polling.
  - When dropping snapshots on a `sessionKey` that has no kept snapshots, appends `StoppedPlayback(sessionKey, ratingKey = null)` so device-scoped `sessionKey` handoffs (tracked user A -> ignored user B on the same player) finalize User A promptly.
  - Exposes `clearSuppressed()` invoked on `true -> false` toggles so a user who is still streaming when tracking is turned back on is picked up on the very next WS tick rather than waiting for the periodic poll interval.

### Race-Safe Mid-Stream Eviction Sequence

```mermaid
sequenceDiagram
    participant Admin as Admin UI
    participant API as PUT /api/v1/users/{id}/tracking
    participant Repo as UserRepository & Caches
    participant Filter as IgnoredUserSessionFilter
    participant Engine as SessionStateEngine (mutex)
    participant Reconciler as In-Flight Reconciler
    participant Consumers as SSE / Guardrails / Webhooks / Metrics

    Admin->>API: { trackingIgnored: true }
    API->>Repo: updateTrackingIgnored(id, true) [tx]
    Repo-->>Repo: Post-commit invalidate TrackingIgnoredUsersSnapshot & MediaUserIdentityCache
    API->>Engine: discardSessionsForUsers(serverId, setOf(id))

    alt In-flight reconcile already passed Filter before toggle
        Reconciler->>Engine: reconcile(staleSnapshot) [waits on mutex]
    end

    Engine->>Engine: Delete active_sessions rows (no playback_history write)
    Engine->>Engine: Bump sessionSetVersion even if !wasTracked && deletedFromDb
    Engine-->>Consumers: Emit SessionStopped(historyRecord=null, suppressStopWebhook=true)
    Note over Consumers: SSE removes card; Metrics update gauges;<br/>Guardrails & Webhook internal state cleaned;<br/>playback.stopped webhook SUPPRESSED.

    opt Stale in-flight reconcile now acquires mutex
        Reconciler->>Engine: handleNewSnapshot(staleSnapshot)
        Engine->>Engine: Sees UserRecord.trackingIgnored == true -> returns null (never resurrects)
    end

    Note over Filter: Subsequent polls/ticks drop snapshot & populate suppressedKeys
    API-->>Admin: 200 { userId, serverId, trackingIgnored: true, discardedStreamCount }
```

### Disconnected-Server & Crash-Recovery Guarantees
- **No active runtime (`runtimeForServerId(serverId) == null`):** Delete matching `active_sessions` rows directly via `activeSessionRepository` and call `liveActiveSessionRepository.invalidateCache()`, preventing stale rows from lingering in `LiveActiveSessionRepository.unloaded`.
- **Unrecovered engine (`!wasTracked && deletedFromDb`):** Always set `working.sessionSetChanged = true` in `discardSessionsForUsers(...)` so `LiveActiveSessionRepository.unloaded` invalidates immediately.
- **Crash recovery / HA leader failover (`SessionStateEngine.ensureRecovered`):** Purge any persisted `active_sessions` rows belonging to `tracking_ignored = true` users without finalizing them to `playback_history` (mirroring disallowed `featurePolicy` media-type purge).

---

## 4. Persistence & Cache Invalidation

### Dual-DB Migration (`V77__add_users_tracking_ignored.sql`)
- **SQLite** (`miru-persistence/src/main/resources/db/migration/sqlite/V77__add_users_tracking_ignored.sql`):
  ```sql
  ALTER TABLE users ADD COLUMN tracking_ignored INTEGER NOT NULL DEFAULT 0;
  ```
- **PostgreSQL** (`miru-persistence/src/main/resources/db/migration/postgres/V77__add_users_tracking_ignored.sql`):
  ```sql
  ALTER TABLE users ADD COLUMN tracking_ignored BOOLEAN NOT NULL DEFAULT FALSE;
  ```
- Expand-only and backward-compatible with rolling-update pods running the prior release.

### Repository & Sync Contracts
- **`UsersTable` / `UserRecord` / `RowMappers`:** Add `trackingIgnored: Boolean = false`.
- **`ExposedUserRepository.upsert(...)`:** Write `trackingIgnored` only on `INSERT`; omit from both `UsersTable.update` and `UsersTable.upsert(onUpdate = ...)` (exact same preservation pattern as `alias`).
- **`MediaUserSyncService.mergeUserRecord(...)`:** Carry `trackingIgnored = existing?.trackingIgnored ?: false` so the `existing == merged` no-op check stays true and hourly syncs avoid unnecessary writes.
- **New `UserRepository` methods:**
  - `updateTrackingIgnored(id: String, ignored: Boolean, updatedAtMs: Long): Either<MiruError.PersistenceError, UserRecord?>`
  - `findAllTrackingIgnored(): Either<MiruError.PersistenceError, List<UserRecord>>`
- **Cache invalidation hooks (`TrackingIgnoredUsersSnapshot`):**
  1. Post-commit after `updateTrackingIgnored(...)`
  2. Post-commit after media server deletion (`MediaServerManagementService.deleteServer`, because `ON DELETE CASCADE` removes `users` rows directly)
  3. On HA leadership handoff (and bypassed completely while `isCacheActive() == false` on followers)
- **`StatsResultCache`:** Explicitly **not** invalidated (no historical data changes).

---

## 5. HTTP API, Guardrails & Tautulli Compat Contracts

### `PUT /api/v1/users/{id}/tracking` (`requireAdmin` + `leaderOnly`)
- **Target validation:** Strictly targets a `users.id` media user row:
  - `400 ValidationError` if `id` is blank.
  - `404 NotFound` if unknown, if `id` is an `auth_accounts.id`, or if the user is upstream-deactivated and unlinked (`user.isDeactivated && accountId == null`, matching `ViewerIdentityResolver.resolveViewer`).
  - `409 Conflict` if `ViewerIdentity.isAnonymousStorageId(user.externalUserId)` (prevents invisible ghost ignores on `supportsUserIdentity = false` servers).
- **Request:**
  ```json
  { "trackingIgnored": true }
  ```
- **Response (`200 OK`):**
  ```json
  {
    "userId": "usr_123",
    "serverId": "srv_456",
    "trackingIgnored": true,
    "discardedStreamCount": 2
  }
  ```

### User & Guardrail DTO Additions
- **`LinkedUserProfileDto`:** Add `trackingIgnored: Boolean = false`.
- **`UserSummaryDto`:** Add `trackingIgnored: Boolean = false` (for merged accounts, `true` when all linked profiles are ignored; per-server truth lives on `linkedProfiles[].trackingIgnored`). Ignored users remain visible in `GET /api/v1/users` and `GET /api/v1/users/{id}`.
- **`GuardrailRulesResponse` (`GET /api/v1/admin/guardrails`):** Add `trackingIgnoredUserCount: Int = 0`, computed in the service layer from `findAllTrackingIgnored()` using the exact same visibility predicate as `StreamsAndUsersService.listUsers`:
  `user.id in linkedMediaUserIds || (!user.isDeactivated && capabilitiesForServer(user.serverId).supportsUserIdentity)`.
- **Tautulli `/api/v2` `get_users` (`TautulliCompatJson.kt`):** Map `user.trackingIgnored == true` -> `keep_history = 0` and `do_notify = 0` (else `1`).
- **OpenAPI parity:** Update `miru-api/src/main/resources/openapi/openapi.yaml` and regenerate `web/src/lib/api/schema.d.ts` (`cd web && bun run api:gen && bun run api:check`).

---

## 6. Frontend UI & Copy Design (`web/`)

### Surfaces
1. **`/users` directory:**
   - Distinct **`Tracking Off`** tag (or `X/Y Tracking Off` when a linked account has some but not all servers ignored), visually distinct from neutral `Unclaimed` and danger `Disabled`.
   - Direct tracking toggle action on unlinked media-user cards.
   - URL-synced `?tracking=ignored` filter (shown whenever `>= 1` visible profile has `trackingIgnored = true`), matching `profiles.some(p => p.trackingIgnored)` so partially ignored multi-server accounts appear alongside fully ignored ones.
2. **`ManageAccountSheet` (`Links` tab):**
   - Per-server tracking toggles rendered **only on already-linked profiles** (separate from the draft `MediaUserPicker` checkboxes) and explicitly badged `Applies immediately`.
   - Nested `ConfirmDialog` wired into `ignoreOutsideAndEscape`, `anyBusy`, and `handleDialogKeydown` (`Cmd/Ctrl+Enter`) so modal keyboard/backdrop dismissal never collides with the outer sheet.
3. **`/users/[id]` user detail page:**
   - Displays tracking status badge and per-server toggle control(s) for both unlinked and linked profiles.
4. **`/admin#guardrails` (`AdminGuardrailsPanel`):**
   - When `trackingIgnoredUserCount > 0`, displays a compact notice phrased in terms of **server profiles** (e.g., *"2 ignored server profiles are exempt from stream guardrails"*) with a direct link to `/users?tracking=ignored`.

### Confirmation Dialog (Turning Tracking OFF)
- Uses `$components/ui/ConfirmDialog.svelte` stating explicitly:
  - **Live Activity, playback history, stats, webhooks, and all stream guardrails will be bypassed** while tracking is off.
  - Activity during the ignored window cannot be recovered later; existing history is kept.
  - If the profile currently has active stream(s), notes they will be cleared from Live Activity immediately without saving to history.
  - Lazily fetches `GET /api/v1/admin/guardrails` on open (cached query): **always** displays the guardrail bypass warning (fail-safe while loading or on error), upgrading its visual emphasis when any rule is in `WARN` or `ENFORCE` mode.
- Turning tracking back **ON** applies immediately with a status toast (no confirmation dialog).

---

## 7. Verification Plan

- **Dual-DB persistence (`:miru-persistence`):** SQLite (`test`) + PostgreSQL (`integrationTest`) contract tests for `V77` migration, `updateTrackingIgnored`, `findAllTrackingIgnored`, `upsert` preservation, and `TrackingIgnoredUsersSnapshot` invalidation (toggle, server delete, follower bypass).
- **Pipeline & concurrency (`:miru-core`, `:miru-app`):** Unit & pipeline tests covering `IgnoredUserSessionFilter` (fast path, WS `PlayingEvent` absorption, `clearSuppressed()` on re-enable, `LocalOwnerPolicy` `"1"` fallback, device-scoped `sessionKey` handoff), `SessionStateEngine` (in-flight reconcile race guard, `discardSessionsForUsers`, `wasTracked == false` `sessionSetVersion` bump, disconnected-server fallback, `ensureRecovered` purge), `SessionWebhookSource` (`suppressStopWebhook = true` cleans state without firing `playback.stopped`), `StreamGuardrailRunner` exemption, and `LiveStreamMetricsBinder`.
- **HTTP & OpenAPI (`:miru-api`, `:miru-app`):** Route auth/leader tests (`PUT /api/v1/users/{id}/tracking` 200/400/403/404/409/503), `GuardrailRulesResponse.trackingIgnoredUserCount` parity with disabled-feature & deactivated users, Tautulli `get_users` `keep_history = 0` & `do_notify = 0`, and `OpenApiRouteParityTest`.
- **Frontend & E2E (`web/`):** Vitest tests for `/users`, `ManageAccountSheet`, `/users/[id]`, `AdminGuardrailsPanel`, plus Playwright E2E (including WCAG 2.2 AA light/dark & `390×844` mobile) and full CI quality gates (`./gradlew check koverXmlReport koverVerify shadowJar integrationTest`, `bun run api:check`, `bun run check`, `bun run test`, `bun run build`, `bun .context/sync-inventory.mjs --check`).
