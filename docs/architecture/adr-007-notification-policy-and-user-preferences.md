# ADR-007: Admin Notification Policy, User Notification Preferences & Delivery Parity

> **Status:** Implemented  
> **Date:** 2026-12-29  
> **Scope:** Interactive notification policy, per-account preferences, enforcement pipeline, and UX parity across `:miru-core` (`notification/`, `persistence/model/`, `persistence/repository/`, `scheduler/`), `:miru-runtime` (`scheduler/engine/`), `:miru-services` (`notification/engine/`, `service/`), `:miru-persistence` (`persistence/table/`, `persistence/exposed/`, Flyway SQLite & PostgreSQL migrations), `:miru-api` (`http/NotificationRoutes`, `http/NotificationDtos`, `http/WebPushRoutes`, `openapi.yaml`), `:miru-app` (`runtime/`, `Application.kt`, `scheduler/builtin/`, `metrics/`), and `web/` (`/settings#notifications`, `/admin#notifications`, `/requests`)  
> **Related Work:** `MRU-372` (Admin Notification Policy, User Notification Preferences & Delivery Parity), `MRU-322` (VAPID Web Push), `MRU-323` (Built-in notification channels & `NotificationCatalog`), `MRU-368` (Failed & available media request notifications), `MRU-296` (Reported issues notifications), `MRU-267` (External native notification channels on `WebhookRail`), [`ADR-006`](adr-006-inbound-webhook-receiver.md), [`docs/security.md`](../security.md), [`docs/compatibility.md`](../compatibility.md)

---

## 1. Scope & Non-Goals

This ADR defines Miru's **two-tier interactive notification control model** (Admin Issuance Policy + Per-Account Notification Preferences), its **authoritative server-side enforcement pipeline**, **runtime Web Push toggle**, and **UX/parity improvements** for both `ADMIN` and `USER` personas.

### In Scope
- Three-layer notification delivery control model: **Admin Issuance Policy** (instance-wide ceiling & automatic default) → **Per-Account Notification Preferences** (cross-device opt-out / channel narrowing) → **Device Transport** (per-browser OS notification & VAPID Web Push subscription + registered device management).
- Canonical **11-topic `NotificationTopic` catalog** partitioning all 18 `UserNotificationKind` values, including splitting `MEDIA_REQUEST_RECEIVED` into pending-approval vs. auto-approved topics with independent burst coalescing.
- Authoritative, non-blocking server-side enforcement (`PolicyEnforcingNotificationEmitter`) sitting upstream of `UserNotificationBus`, `UserNotificationFrames` (SSE), and `WebPushDispatcher` (VAPID).
- Runtime admin toggle for VAPID Web Push (`webPushEnabled`) without container restart, plus additive `disabledReason` reporting and always-returned device subscription lists for cleanup.
- Dual-DB (SQLite + PostgreSQL) expand/contract persistence schema, caching, and multi-replica HA semantics.
- Transition-only automated scheduled task & backup failure alerting (`ScheduledJobService` → `CoreRuntime`) with zero-spam guards.
- Dedicated **`/settings#notifications`** (User & Admin) and **`/admin#notifications`** (Admin Policy) UI tabs, registered push device management UI, persona-aware Settings copy, and `/requests` `inlineScope` parity.

### Explicitly Out of Scope (Follow-Up Work)
- **Persisted Notification Center / Inbox history** (storing delivered alerts past the ephemeral 2-minute SSE replay buffer, unread counts, mark-all-read). That is an orthogonal storage/UX feature that can layer cleanly on top of `PolicyEnforcingNotificationEmitter` later.
- **Quiet hours / Do Not Disturb schedules** and per-media-server scoping for interactive notifications.
- **External notification destinations** (Discord, Telegram, ntfy, Apprise) — those belong to Miru's outbound `WebhookRail` (`MRU-267`) under **Admin → Webhooks**.
- **New viewer-facing notification kinds** beyond `media_request_available` (e.g., request approved/declined/failed for the requester, seasonal Wrapped ready). Adding them later requires only declaring a new `NotificationTopic` with `NotificationAudience.ALL_USERS` and emitting it; policy, preferences, API, and UI adapt automatically.

---

## 2. Decision Summary

1. **Single-ceiling Admin Policy acting as automatic default:** Each `NotificationTopic` has one instance-wide `NotificationDeliveryMode` (`OFF`, `IN_APP`, or `IN_APP_AND_PUSH`) configured by admins in **Admin → Notifications**. That mode acts as both the **upper bound (ceiling)** and the **automatic default** for every account without a personal override. When `IN_APP_AND_PUSH` is configured, both in-app toasts and push eligibility are enabled automatically for all eligible accounts, and individual users can opt out (`OFF`) or narrow to `IN_APP` in **Settings → Notifications** (note: browser OS permission and VAPID `PushSubscription` remain per-device opt-in via browser gesture as required by Web Push standards).
2. **Non-destructive clamping over three monotonic tiers:** Effective delivery is evaluated dynamically at dispatch and read time as `effectiveMode = min(savedUserMode ?: policyMode, policyMode)` across `OFF < IN_APP < IN_APP_AND_PUSH`, then intersected with the emitted notification's channels (`notification.channels ∩ effectiveMode.toChannels()`). Lowering an admin policy never overwrites user preference rows; raising it later restores their prior choice. Requiring `IN_APP` whenever `BROWSER_PUSH` is active prevents silent notification loss on visible tabs (where `service-worker.ts` suppresses duplicate OS banners assuming an in-app toast handles visible windows).
3. **11 semantic topics over 18 wire kinds:** `NotificationCatalog` partitions all 18 `UserNotificationKind` entries into 11 user-meaningful `NotificationTopic` values grouped into **Alerts & Activity** and **Background Actions**, with explicit `NotificationAudience` (`ADMIN` vs. `ALL_USERS`). Splitting `MEDIA_REQUEST_RECEIVED` into `media_requests_pending` and `media_requests_auto_approved` (while preserving the wire `kind = "media_request_received"` and separate burst coalescing) solves the #1 admin noise complaint without breaking SSE clients or adding bespoke filter columns.
4. **Authoritative, fail-closed server-side enforcement (`PolicyEnforcingNotificationEmitter`):** Filtering happens on the server before `UserNotificationBus`, never in the browser. A non-blocking bounded worker resolves admin policy + target account preferences, computes `effectiveChannels`, drops empty results (and fails closed on persistence errors), and delegates only permitted channels to `UserNotificationBus` — guaranteeing zero leaked SSE frames, zero replay-buffer pollution, and zero unwanted Web Push dispatches.
5. **Dedicated UI tabs & parity fixes:** Promote personal notifications out of `SettingsPreferencesPanel.svelte` into a dedicated **`/settings#notifications`** tab (device opt-in, **Registered push devices** revoke list backed by existing `WebPushRoutes`, and role/capability/policy-scoped per-topic controls), add a dedicated **`/admin#notifications`** tab for Admin Issuance Policy + runtime Web Push control, add `inlineScope = "requests:queue"` parity on `/requests`, and add zero-spam transition-only automated scheduled task/backup failure notifications.
6. **Dual-DB parity & zero-stale-cache HA:** Persist settings in three small Lane 1 Exposed tables (`notification_policy_settings`, `notification_topic_policies`, `account_notification_preferences`) with SQLite/PostgreSQL Flyway parity. Wrap reads in single-node caches bypassed when `leaderElectionEnabled == true` (matching `CachingUserPreferencesRepository`) so follower preference writes take immediate effect on the leader without an extra `LISTEN/NOTIFY` channel.

---

## 3. Architectural Options & Trade-Offs

### 3.1 Topic Granularity

| Option | Description | Decision |
|---|---|---|
| **A: 11 semantic `NotificationTopic`s** | Exhaustive partition of all 18 `UserNotificationKind`s (with `MEDIA_REQUEST_RECEIVED` split into pending vs. auto-approved). | **Chosen.** Concise UI (~1 row for `USER`, up to 11 capability-filtered rows for `ADMIN`), cleanly separates admin vs. viewer audiences and failures vs. completions, and uses a uniform `topic → deliveryMode` schema. |
| **B: Per-`NotificationCategory` (6 buckets)** | One toggle each for `IMPORTS`, `LIBRARIES`, `TASKS`, `BACKUPS`, `REQUESTS`, `ISSUES`. | **Rejected.** `REQUESTS` mixes admin-only (`received`, `failed`) with viewer-facing (`available`) alerts, and `TASKS`/`BACKUPS` mix routine completions with critical failures. |
| **C: Per-`UserNotificationKind` (18 raw rows)** | One row for every enum value (e.g., 6 separate import/reconcile rows). | **Rejected.** Overwhelming UI clutter, still cannot distinguish pending-approval vs. auto-approved requests, and breaks group muting when a new kind is added under an existing workflow. |

### 3.2 Admin Policy Control Model

| Option | Description | Decision |
|---|---|---|
| **A: Single ceiling mode (`policyMode`)** | One 3-state mode (`OFF` / `IN_APP` / `IN_APP_AND_PUSH`) per topic serving as both ceiling and automatic default; users opt out or narrow. | **Chosen.** Simple mental model, single control per row in Admin UI, eliminates impossible `default > ceiling` states, and naturally makes new notifications work out-of-the-box with user opt-out. |
| **B: Separate ceiling + default modes** | Two controls per topic (what users *may* enable vs. what they *start* with). | **Rejected.** Doubles UI complexity per row for marginal value, since OS/Web Push is already per-device opt-in and every current topic is high-signal by default. |

### 3.3 Channel Representation

| Option | Description | Decision |
|---|---|---|
| **A: Monotonic `NotificationDeliveryMode` (`OFF`, `IN_APP`, `IN_APP_AND_PUSH`)** | Ordered enum mapping deterministically to `Set<NotificationChannel>`. | **Chosen.** Prevents the `BROWSER_PUSH`-without-`IN_APP` silent-drop bug on visible tabs (where SW suppresses banners), maps 1:1 to a 3-segment control, and still dispatches via `NotificationChannel` sets so future external channels remain orthogonal. |
| **B: Arbitrary `Set<NotificationChannel>` checkboxes** | Independent In-app and Push toggles (allowing Push-only). | **Rejected.** Creates a footgun with `service-worker.ts` visible-tab suppression and doubles click targets per row. |

### 3.4 Filtering Boundary

| Option | Description | Decision |
|---|---|---|
| **A: Server-side enforcement upstream of `UserNotificationBus`** | `PolicyEnforcingNotificationEmitter` resolves policy & preferences before `UserNotificationBus.emit(...)`. | **Chosen.** Authoritative across SSE, reconnect replay buffer, and `WebPushDispatcher`; zero leaked frames or wasted VAPID encrypt/POST work; requires zero changes to `UserNotificationBus`, `UserNotificationFrames`, or `WebPushDispatcher` channel logic. |
| **B: Client-side filtering in `ToastsStore`** | Always broadcast over SSE and hide muted items in browser JS. | **Rejected.** Cannot control server-side `WebPushDispatcher`, leaks admin-disabled notifications over SSE, and wastes the 10-entry per-account replay buffer on muted items. |

### 3.5 Automated Scheduled Job Failure Alerting

| Option | Description | Decision |
|---|---|---|
| **A: Transition-only alerting (DB `lastStatus` + in-memory guard)** | Emit automated failure alerts only when a `CRON`/`STARTUP` run transitions from non-`FAILED` into `FAILED`, skipping best-effort telemetry/update jobs. | **Chosen.** Alerts admins immediately when nightly backups or syncs break without spamming every 10 minutes during an upstream outage or DB hiccup. |
| **B: Alert on every failed cron run** | Broadcast on every `FAILED` execution. | **Rejected.** Causes severe push fatigue (e.g., `media_requests_sync` runs every 10 minutes → 6 pushes/hour during Seerr maintenance). |
| **C: Manual-only alerts (status quo)** | Never emit `UserNotification`s for cron failures. | **Rejected.** Leaves admins blind to silent nightly SQLite backup or sync failures unless they configure external webhooks. |

---

## 4. Core Domain Model & Topic Catalog

All domain enums, descriptors, and pure evaluation logic live in `:miru-core` under `app.hononeko.miru.notification` (zero Ktor, Exposed, or BouncyCastle dependencies).

### 4.1 Core Types (`:miru-core/notification`)

```kotlin
enum class NotificationDeliveryMode(
    val wireValue: String,
    val rank: Int,
) {
    OFF("off", 0),
    IN_APP("in_app", 1),
    IN_APP_AND_PUSH("in_app_and_push", 2),
    ;

    fun toChannels(): Set<NotificationChannel> =
        when (this) {
            OFF -> emptySet()
            IN_APP -> NotificationChannel.IN_APP_ONLY
            IN_APP_AND_PUSH -> NotificationChannel.IN_APP_AND_PUSH
        }

    fun clampTo(ceiling: NotificationDeliveryMode): NotificationDeliveryMode =
        if (this.rank <= ceiling.rank) this else ceiling
}

enum class NotificationAudience(val wireValue: String) {
    ADMIN("admin"),
    ALL_USERS("all_users"),
}

enum class NotificationTopicGroup(val wireValue: String) {
    ALERTS("alerts"),
    ACTIONS("actions"),
}

enum class NotificationCapabilityGate(val wireValue: String) {
    NONE("none"),
    MEDIA_REQUESTS("media_requests"),
    REPORTED_ISSUES("reported_issues"),
    SQLITE_BACKUPS("sqlite_backups"),
}
```

### 4.2 Exhaustive 11-Topic Catalog (`NotificationTopic` & `NotificationCatalog`)

`NotificationCatalog` maintains compile-time exhaustive mappings in both directions:
- Every `NotificationTopic` declares a `NotificationTopicDescriptor(topic, category, group, audience, supportedModes, defaultMode, capabilityGate)`.
- Every `UserNotificationKind` maps to a default `NotificationTopic` via exhaustive `when (kind)` — adding a new `UserNotificationKind` without assigning its topic fails compilation.

| `NotificationTopic` (`wireValue`) | `category` | `group` | `audience` | Covered `UserNotificationKind`s | `supportedModes` | `defaultMode` | `capabilityGate` |
|---|---|---|---|---|---|---|---|
| `MEDIA_REQUESTS_PENDING` (`media_requests_pending`) | `REQUESTS` | `ALERTS` | `ADMIN` | `MEDIA_REQUEST_RECEIVED` *(needs approval)* | `OFF`, `IN_APP`, `IN_APP_AND_PUSH` | `IN_APP_AND_PUSH` | `MEDIA_REQUESTS` |
| `MEDIA_REQUESTS_AUTO_APPROVED` (`media_requests_auto_approved`) | `REQUESTS` | `ALERTS` | `ADMIN` | `MEDIA_REQUEST_RECEIVED` *(auto-approved)* | `OFF`, `IN_APP`, `IN_APP_AND_PUSH` | `IN_APP_AND_PUSH` | `MEDIA_REQUESTS` |
| `MEDIA_REQUESTS_FAILED` (`media_requests_failed`) | `REQUESTS` | `ALERTS` | `ADMIN` | `MEDIA_REQUEST_FAILED` | `OFF`, `IN_APP`, `IN_APP_AND_PUSH` | `IN_APP_AND_PUSH` | `MEDIA_REQUESTS` |
| `MEDIA_REQUESTS_AVAILABLE` (`media_requests_available`) | `REQUESTS` | `ALERTS` | `ALL_USERS` | `MEDIA_REQUEST_AVAILABLE` | `OFF`, `IN_APP`, `IN_APP_AND_PUSH` | `IN_APP_AND_PUSH` | `MEDIA_REQUESTS` |
| `MEDIA_ISSUES_REPORTED` (`media_issues_reported`) | `ISSUES` | `ALERTS` | `ADMIN` | `MEDIA_ISSUE_REPORTED` | `OFF`, `IN_APP`, `IN_APP_AND_PUSH` | `IN_APP_AND_PUSH` | `REPORTED_ISSUES` |
| `SCHEDULED_TASKS_FAILED` (`scheduled_tasks_failed`) | `TASKS` | `ALERTS` | `ADMIN` | `SCHEDULED_JOB_FAILED` *(cron + manual)* | `OFF`, `IN_APP`, `IN_APP_AND_PUSH` | `IN_APP_AND_PUSH` | `NONE` |
| `BACKUPS_FAILED` (`backups_failed`) | `BACKUPS` | `ALERTS` | `ADMIN` | `BACKUP_FAILED` *(cron + manual)* | `OFF`, `IN_APP`, `IN_APP_AND_PUSH` | `IN_APP_AND_PUSH` | `SQLITE_BACKUPS` |
| `IMPORTS_AND_RECONCILE` (`imports_and_reconcile`) | `IMPORTS` | `ACTIONS` | `ADMIN` | `IMPORT_{COMPLETED,FAILED}`, `RECONCILE_{PREVIEW,APPLY}_{COMPLETED,FAILED}` | `OFF`, `IN_APP`, `IN_APP_AND_PUSH` | `IN_APP_AND_PUSH` | `NONE` |
| `LIBRARY_SYNC` (`library_sync`) | `LIBRARIES` | `ACTIONS` | `ADMIN` | `LIBRARY_SYNC_COMPLETED`, `LIBRARY_SYNC_FAILED` | `OFF`, `IN_APP`, `IN_APP_AND_PUSH` | `IN_APP_AND_PUSH` | `NONE` |
| `BACKUPS_COMPLETED` (`backups_completed`) | `BACKUPS` | `ACTIONS` | `ADMIN` | `BACKUP_CREATED`, `BACKUP_VERIFIED`, `BACKUP_S3_UPLOADED` | `OFF`, `IN_APP`, `IN_APP_AND_PUSH` | `IN_APP_AND_PUSH` | `SQLITE_BACKUPS` |
| `SCHEDULED_TASKS_COMPLETED` (`scheduled_tasks_completed`) | `TASKS` | `ACTIONS` | `ADMIN` | `SCHEDULED_JOB_COMPLETED` *(manual)* | `OFF`, `IN_APP` | `IN_APP` | `NONE` |

`UserNotification` adds one defaulted field (preserving source compatibility for all producers):

```kotlin
data class UserNotification(
    ...
    val channels: Set<NotificationChannel> = NotificationCatalog.defaultChannelsFor(kind),
    val topic: NotificationTopic = NotificationCatalog.defaultTopicFor(kind),
)
```

Only `MediaRequestNotifications.kt` passes an explicit `topic` (`MEDIA_REQUESTS_PENDING` vs. `MEDIA_REQUESTS_AUTO_APPROVED`) while keeping `kind = UserNotificationKind.MEDIA_REQUEST_RECEIVED`.

### 4.3 Pure Delivery Policy Evaluator (`NotificationDeliveryPolicyEvaluator`)

Given a `NotificationTopicDescriptor`, `NotificationPolicySnapshot`, and optional `savedUserMode`:

1. `maxSupported = descriptor.supportedModes.maxBy { it.rank }`
2. `policyMode = (policy.topicModes[topic] ?: descriptor.defaultMode).clampTo(maxSupported)`
3. `effectiveMode = (savedUserMode ?: policyMode).clampTo(policyMode)`
4. `effectiveChannels = notification.channels intersect effectiveMode.toChannels()`

**Invariants:**
- **Producer narrowing preserved:** `BACKUP_VERIFIED` and FAST `LIBRARY_SYNC_COMPLETED` emit `channels = IN_APP_ONLY`. Even when `effectiveMode == IN_APP_AND_PUSH`, `IN_APP_ONLY ∩ IN_APP_AND_PUSH == IN_APP_ONLY` (never escalated to push).
- **Admin ceiling enforced:** When `policyMode == IN_APP`, `BROWSER_PUSH` is stripped even if `savedUserMode == IN_APP_AND_PUSH`. When `policyMode == OFF`, `effectiveChannels` is empty and the notification is dropped.
- **Role isolation:** `NotificationTopicDescriptor.isVisibleTo(role: MiruRole)` returns `true` for all topics when `role == MiruRole.ADMIN`, and `audience == NotificationAudience.ALL_USERS` when `role == MiruRole.USER`.

---

## 5. Enforcement Pipeline, Runtime Web Push & Automated Alerts

### 5.1 `PolicyEnforcingNotificationEmitter` (`:miru-services/notification/engine`)

Implements `UserNotificationEmitter` and `RealtimeLifecycle` (single-responsibility wrapper around `UserNotificationBus`):

```text
Producers ──► PolicyEnforcingNotificationEmitter.emit(notification)
                   │ 1. Quick pre-sanitize (reject blank accountId/title/empty channels)
                   │ 2. Non-blocking trySend into Channel(capacity = 512, DROP_OLDEST)
                   ▼
              Worker coroutine (leader-managed, sequential FIFO per emitter)
                   │ 3. Load NotificationPolicySnapshot (cached on single-node; direct DB in HA)
                   │ 4. Load targetAccountId overrides (cached on single-node; direct DB in HA)
                   │ 5. On DB Left -> log WARN, increment drop metric, drop (fail-closed)
                   │ 6. Evaluate effectiveChannels via NotificationDeliveryPolicyEvaluator
                   │ 7. If non-empty -> delegateBus.emit(notification.copy(channels = effectiveChannels))
                   ▼
              UserNotificationBus
                   ├──► UserNotificationFrames (SSE /api/v1/streams/events, if IN_APP)
                   └──► WebPushDispatcher (VAPID push, if BROWSER_PUSH && webPushService.isEffectivelyAvailable())
```

**Wiring & Lifecycle Contract (`CoreRuntime.kt`, `ShutdownCoordinator.kt` & `Application.kt`):**
- Add `val userNotificationEmitter: UserNotificationEmitter` to `CoreRuntime` and `StreamingRouteDeps` (defaulting to `userNotificationBus ?: UserNotificationEmitter.Noop` for isolated route tests that construct `StreamingRouteDeps` directly).
- `StreamsAndUsersRoutes` and `WebPushDispatcher` consume **`userNotificationBus`** (post-policy-filtering).
- **Every producer** (`ImportRuntime`, `MediaRequestSyncService`, `ReportedIssueSyncService`, `ScheduledJobService` automated failure hook, `LibraryRoutes`, `ScheduledJobRoutes`, `BackupRoutes`) receives **`userNotificationEmitter`** (`PolicyEnforcingNotificationEmitter`), ensuring zero bypass paths.
- **Queue capacity & single-transaction policy snapshot:** Use a `512`-slot bounded `Channel` (`DROP_OLDEST`) so multi-admin sync bursts (e.g., `20 admins × 3 requests + 3 issues`) never drop prematurely. `ExposedNotificationPolicyRepository.getPolicySnapshot()` reads `notification_policy_settings` and `notification_topic_policies` inside a single `exposedReadQuery` transaction; on single-node deployments, `CachingNotificationPolicyRepository` caches the snapshot as a 1-element `ReferenceTableSnapshot` (matching `CachingAuthAccountLinksRepository`).
- **Lifecycle ordering in `CoreRuntime.leaderLifecycles`:**
  1. **Start order (sequential FIFO):** `startLeaderManagedLifecycles` runs `leaderLifecycles` in declaration order — register `notification-policy-router` **first**, before `web-push-dispatcher`, `stream-guardrail-runner`, and `scheduled-jobs`, so the router is already consuming before any producer starts.
  2. **Stop semantics (parallel `stopAllWithBudget`):** Because `ShutdownCoordinator.stopAllWithBudget` stops all `leaderLifecycles` **concurrently** under `OVERALL_SHUTDOWN_BUDGET` (not sequentially in reverse), `PolicyEnforcingNotificationEmitter.stop()` closes its channel to new submissions, drains already-queued items into `UserNotificationBus` within a short bounded timeout (`<= 1 s`), and cancels its worker job. Notifications emitted after shutdown starts are best-effort ephemeral (consistent with `cancelSseStreams()` terminating active SSE connections at the start of `ApplicationStopping`).
  3. **Cache invalidation (`CoreRuntime.cacheInvalidatables`):** Runs after leader workers stop on leadership loss, invalidating `CachingNotificationPolicyRepository`, `CachingAccountNotificationPreferencesRepository`, `webPushService`, and clearing `userNotificationBus`.
- **Test safety:** When `miruModule` runs with `manageRealtimeLifecycle = false` in isolated tests that pass a plain `UserNotificationBus`, `UserNotificationBus` continues to implement `UserNotificationEmitter` synchronously with zero test regressions.

### 5.2 Runtime Web Push Policy Integration (`WebPushService` & `WebPushDispatcher`)

Split environment availability from runtime admin policy:

```kotlin
enum class WebPushDisabledReason(val wireValue: String) {
    ENV_DISABLED("env_disabled"),
    ENCRYPTION_KEY_MISSING("encryption_key_missing"),
    ADMIN_POLICY_DISABLED("admin_policy_disabled"),
}
```

- `WebPushService` accepts an optional `isWebPushPolicyEnabled: suspend () -> Either<MiruError, Boolean> = { Either.Right(true) }` dependency (wired in `CoreRuntime` to `notificationPolicyRepository.getPolicySnapshot().map { it.webPushEnabled }`, **failing closed to `ADMIN_POLICY_DISABLED` on DB read error** so a DB glitch never dispatches push traffic when policy may have disabled it).
- `WebPushService.isEnvironmentAvailable`: `config.enabled && CredentialCrypto.isValidKey(encryptionKey)`.
- `WebPushService.disabledReason(): WebPushDisabledReason?`:
  1. If `!config.enabled` → `ENV_DISABLED`
  2. If `!CredentialCrypto.isValidKey(encryptionKey)` → `ENCRYPTION_KEY_MISSING`
  3. If `isWebPushPolicyEnabled()` returns `Right(false)` or `Left(...)` → `ADMIN_POLICY_DISABLED` (logging `WARN` on `Left`)
  4. Otherwise `null` (effectively available).
- **Zero-restart runtime toggle wiring (`CoreRuntime.createCoreWebPushComponents` & `WebPushDispatcher`):**
  - `CoreRuntime.createCoreWebPushComponents` MUST check `service.isEnvironmentAvailable` (NOT `isEffectivelyAvailable()`) when deciding whether to allocate `webPushScope`, `OkHttpWebPushHttpPoster`, and `WebPushDispatcher` — otherwise booting Miru with `web_push_enabled = false` in the DB would leave `webPushDispatcher == null` until a container restart.
  - **`WebPushDispatcher.start()`** also gates startup on `webPushService.isEnvironmentAvailable`, while `dispatchNotification(...)` and `sendTestPush(...)` evaluate `webPushService.disabledReason()` dynamically. Toggling `webPushEnabled` in **Admin → Notifications** therefore takes effect **immediately at runtime without restarting Miru**.
- **Always return `subscriptions` in `GET /api/v1/auth/me/push-subscriptions`:** Even when `disabledReason != null`, interactive accounts still receive their existing `subscriptions` array (with `enabled = false`, `vapidPublicKey = null`, `disabledReason = ...`) so users can inspect and delete stale subscriptions via `DELETE /api/v1/auth/me/push-subscriptions/{id}`.
- **Non-destructive client sync when admin disables Web Push (`browserNotifications.svelte.ts`):** In `BrowserNotificationsController.syncServerPushConfig`, split `existingHashRegisteredOnServer = Boolean(existing && existingHash && serverHashes.has(existingHash))` from the VAPID key comparison. **Never** auto-call `existing.unsubscribe()` when `existingHashRegisteredOnServer` is `true` or when `config.disabledReason === 'admin_policy_disabled'` — otherwise temporarily toggling Web Push off in Admin Policy would permanently destroy valid browser `PushSubscription`s on tabs whose `localStorage` was cleared (e.g., iOS Safari). Only clean up local subscriptions that genuinely do not belong to the active account (`existing && !existingHashRegisteredOnServer && config.enabled`).
- **`POST /api/v1/auth/me/push-subscriptions` and `/test`:** Fail closed with `409 Conflict` when `disabledReason != null` (with a clear human-readable message distinguishing env vs. admin policy).
- **Update test push `actionHref`:** Change `WebPushDispatcher.sendTestPush` `actionHref` from `"/settings#preferences"` to `"/settings#notifications"`.
- **LAN-only local OS alert preservation:** Disabling `webPushEnabled` stops all outbound VAPID relay calls while leaving `BROWSER_PUSH` intact in SSE `channels` when the topic's `effectiveMode == IN_APP_AND_PUSH`, preserving hidden-tab local `Notification` API alerts for air-gapped/LAN-only deployments.

### 5.3 Transition-Only Automated Scheduled Task & Backup Failure Alerts

- Add `val notifyAdminsOnAutomatedFailure: Boolean = true` to `ScheduledJobDefinition` (`:miru-core/scheduler/ScheduledJobModels.kt`).
  - Set `notifyAdminsOnAutomatedFailure = false` on best-effort external check jobs (`BuiltInScheduledJobs.RELEASE_UPDATE_CHECK`, `BuiltInScheduledJobs.VERSION_TELEMETRY`) so transient GitHub/telemetry hiccups never wake up admins.
- Add an optional constructor callback to `ScheduledJobService` (`:miru-runtime/scheduler/engine/ScheduledJobService.kt`, keeping `:miru-runtime` decoupled from auth/services):
  ```kotlin
  private val onAutomatedJobFailed: (suspend (ScheduledJobDefinition, ScheduledJobRunRecord) -> Unit)? = null
  ```
- **Dual transition guard & lock-free dispatch in `ScheduledJobService` (survives restarts AND DB outages):**
  - Maintain `private val alertedFailedJobIds: MutableSet<String> = ConcurrentHashMap.newKeySet()` (cleared in `stop()`).
  - Have `persistCompletion(definition, completedRun): Boolean` compute and return `shouldNotifyAutomatedFailure`:
    - Before upserting `updatedJob`, capture `val existingResult = repository.findJobById(definition.id)` and `val previousStatus = existingResult.getOrNull()?.lastStatus`.
    - If `completedRun.status == ScheduledJobRunStatus.SUCCEEDED`: remove `definition.id` from `alertedFailedJobIds` and return `false`.
    - If `completedRun.status == ScheduledJobRunStatus.FAILED && completedRun.triggerType != ScheduledJobTriggerType.MANUAL && definition.notifyAdminsOnAutomatedFailure`:
      - Return `true` ONLY when `previousStatus != ScheduledJobRunStatus.FAILED` **and** `alertedFailedJobIds.add(definition.id)` returns `true`.
      - If `existingResult.isLeft()` (DB itself is failing), `alertedFailedJobIds.add(definition.id)` still guarantees at most **one** alert until the job recovers (`SUCCEEDED`), preventing DB-outage alert storms.
  - Inside `executeJob(...)`, capture `shouldNotify = persistCompletion(definition, completedRun)`, **release `runningJobs.remove(definition.id)` and `mutex.unlock()` in `finally` FIRST**, and invoke `onAutomatedJobFailed` **strictly after unlocking the per-job mutex** (wrapped in `Either.catch` so a notification failure never propagates or disrupts the scheduler loop).
  - Note on `MANUAL` runs: manual triggers via `POST /api/v1/admin/jobs/{id}/run` still notify the initiating admin directly in `ScheduledJobRoutes.kt` and never fire `onAutomatedJobFailed` (zero duplicates). Automated `database_backup` failures continue emitting `WebhookEvent.BackupFailed` independently of interactive notifications.
- **Wiring in `CoreRuntime.kt`:**
  - Resolves active non-unclaimed `ADMIN` account IDs via `authAccountRepository.findAll()` (`!disabled && !isUnclaimed() && role.equals("ADMIN", ignoreCase = true)`).
  - For `definition.id == BuiltInScheduledJobs.DATABASE_BACKUP`: emits `UserNotificationKind.BACKUP_FAILED` (`topic = NotificationTopic.BACKUPS_FAILED`, `inlineScope = "admin:backups"`, `actionHref = "/admin#backups"`, `actionLabel = "View backups"`, `dedupeKey = "admin:backup:scheduled:${run.id}"`).
  - For all other jobs: emits `UserNotificationKind.SCHEDULED_JOB_FAILED` (`topic = NotificationTopic.SCHEDULED_TASKS_FAILED`, `inlineScope = "admin:tasks"`, `actionHref = "/admin#tasks"`, `actionLabel = "View tasks"`, `dedupeKey = "admin:job:${run.jobId}:${run.id}"`).
  - Emits through `userNotificationEmitter` (`PolicyEnforcingNotificationEmitter`), so Admin Policy and personal preferences govern automated alerts uniformly.

### 5.4 Media Requests Split Burst Coalescing & `/requests` `inlineScope` Parity

In `MediaRequestNotifications.kt`:
- Split `SyncRequestNotificationPlan.createdForAdminInApp` into:
  - `pendingForAdminInApp` (requests where `merged.requestStatus == CanonicalRequestStatus.PENDING`) → emitted with `topic = NotificationTopic.MEDIA_REQUESTS_PENDING`, `inlineScope = "requests:queue"`.
  - `autoApprovedForAdminInApp` (newly created non-pending, non-failed, non-available requests) → emitted with `topic = NotificationTopic.MEDIA_REQUESTS_AUTO_APPROVED`, `inlineScope = "requests:queue"`.
- Burst-coalesce each list independently (`> MEDIA_REQUEST_BURST_COALESCE_THRESHOLD`) with **distinct `dedupeKey` prefixes** (`media-request-pending:batch:...` vs. `media-request-auto:batch:...`) so simultaneous pending and auto-approved bursts never collide in `ToastsStore` and muting `media_requests_auto_approved` never hides pending requests or leaks auto-approved counts into a pending burst.
- Add `inlineScope = "requests:queue"` to admin `MEDIA_REQUEST_FAILED` notifications as well (keep `inlineScope = null` on viewer-targeted `MEDIA_REQUEST_AVAILABLE`).
- Register `toastsStore.registerInlineScope('requests:queue')` in `web/src/routes/requests/+page.svelte` (matching `web/src/routes/issues/+page.svelte`). Verified that none of the 7 client-side `toastsStore.push(...)` calls in `requests/+page.svelte` (sync result, Approve Undo, Approve/Decline/Retry/Cancel feedback) set `inlineScope`, so interactive triage toasts remain unaffected while redundant background sync toasts are suppressed.

---

## 6. Persistence Schema, Caching & HA Semantics

### 6.1 Expand/Contract Flyway Migration (`V<N>__notification_policy_and_preferences.sql`)

Uses the next sequential Flyway version at implementation time (strictly matching filenames and semantics under both `miru-persistence/src/main/resources/db/migration/sqlite/` and `postgres/`). Purely additive — backward-compatible with the prior release during rolling updates.

**SQLite:**
```sql
CREATE TABLE notification_policy_settings (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    web_push_enabled INTEGER NOT NULL DEFAULT 1 CHECK (web_push_enabled IN (0, 1)),
    updated_at_ms INTEGER NOT NULL
);

CREATE TABLE notification_topic_policies (
    topic TEXT PRIMARY KEY,
    delivery_mode TEXT NOT NULL CHECK (delivery_mode IN ('OFF', 'IN_APP', 'IN_APP_AND_PUSH')),
    updated_at_ms INTEGER NOT NULL
);

CREATE TABLE account_notification_preferences (
    account_id TEXT NOT NULL REFERENCES auth_accounts(id) ON DELETE CASCADE,
    topic TEXT NOT NULL,
    delivery_mode TEXT NOT NULL CHECK (delivery_mode IN ('OFF', 'IN_APP', 'IN_APP_AND_PUSH')),
    updated_at_ms INTEGER NOT NULL,
    PRIMARY KEY (account_id, topic)
);
```

**PostgreSQL:**
```sql
CREATE TABLE notification_policy_settings (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    web_push_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    updated_at_ms BIGINT NOT NULL
);

CREATE TABLE notification_topic_policies (
    topic TEXT PRIMARY KEY,
    delivery_mode TEXT NOT NULL CHECK (delivery_mode IN ('OFF', 'IN_APP', 'IN_APP_AND_PUSH')),
    updated_at_ms BIGINT NOT NULL
);

CREATE TABLE account_notification_preferences (
    account_id TEXT NOT NULL REFERENCES auth_accounts(id) ON DELETE CASCADE,
    topic TEXT NOT NULL,
    delivery_mode TEXT NOT NULL CHECK (delivery_mode IN ('OFF', 'IN_APP', 'IN_APP_AND_PUSH')),
    updated_at_ms BIGINT NOT NULL,
    PRIMARY KEY (account_id, topic)
);
```

**Sparse-row semantics:**
- Missing `notification_policy_settings` row = `web_push_enabled = true`.
- Missing `notification_topic_policies` row for a topic = `descriptor.defaultMode`. When an admin sets a topic back to `descriptor.defaultMode`, the row may either be deleted (preferred, keeps `customized` exact) or stored and compared against `descriptor.defaultMode`. Deleting rows equal to `descriptor.defaultMode` keeps `notification_topic_policies` minimal and clean.
- Missing `account_notification_preferences` row = inherit `policyMode` (no personal override). Setting a topic to `null` deletes the row; `POST /reset` deletes all rows for `account_id`.
- Unknown topic strings in the DB (e.g., during a rolling downgrade from a newer version) are **silently ignored** on read rather than throwing a deserialization error.
- Account deletion cascades cleanly via `ON DELETE CASCADE`.

### 6.2 Persistence Lane, Repositories & HA Caching

- **Lane 1 Exposed DSL** (`NotificationTables.kt` in `miru-persistence/.../persistence/table/`, `ExposedNotificationPolicyRepository.kt` and `ExposedAccountNotificationPreferencesRepository.kt` in `miru-persistence/.../persistence/exposed/`).
- **Atomic multi-row writes:** Batch updates (`updateAdminPolicy`, `updateMyPreferences`, `resetAdminPolicy`) wrap all upserts/deletes inside a single `transactionRunner.writeTransaction { ... }` so partial writes cannot happen on error.
- **Caching (`:miru-core/persistence/repository`):**
  - `CachingNotificationPolicyRepository` uses `ReferenceTableSnapshot` (`isCacheActive = { !leaderElectionEnabled }`), invalidating post-commit via `runAfterTransactionCommit`.
  - `CachingAccountNotificationPreferencesRepository` uses `BoundedTtlCache<String, Map<NotificationTopic, NotificationDeliveryMode>>` (`maxEntries = 1_024`, `isCacheActive = { !leaderElectionEnabled }`), invalidating the mutated `accountId` post-commit via `runAfterTransactionCommit`.
- **Multi-replica HA behavior (`LEADER_ELECTION_ENABLED=true` on PostgreSQL):**
  - Both caches are bypassed (`isCacheActive == false`), so reads hit PostgreSQL directly (tiny PK lookups on indexed tables with < 12 rows per account).
  - Admin policy mutations (`PUT` / `POST /reset`) are `leaderOnly` (matching `BackupRoutes`, `MediaRequestRoutes`, `ExternalIntegrationRoutes`).
  - User preference reads & mutations (`GET` / `PUT` / `POST /reset`) are **follower-safe** (matching `/api/v1/auth/me/preferences`), and writes on any follower are immediately visible to the leader's `PolicyEnforcingNotificationEmitter` on the very next notification with zero extra `LISTEN/NOTIFY` complexity.

---

## 7. HTTP API, Auth Policies & OpenAPI Contract

All new endpoints mount in `NotificationRoutes.kt` (`:miru-api/http/`), pass `verifyApiRouteAuthPolicies`, and are specified in `miru-api/src/main/resources/openapi/openapi.yaml` (verified 1:1 by `OpenApiRouteParityTest`, with `web/src/lib/api/schema.d.ts` regenerated via `cd web && bun run api:gen`).

### 7.1 Endpoint Matrix

| Method & Path | Auth Policy | Leader-Only | Purpose |
|---|---|---|---|
| `GET /api/v1/admin/notifications/policy` | `requireAdmin` | No | Read instance notification policy, runtime/env Web Push status, and active capability flags |
| `PUT /api/v1/admin/notifications/policy` | `requireAdmin` | **Yes** | Update `webPushEnabled` and/or topic policy overrides (partial map) |
| `POST /api/v1/admin/notifications/policy/reset` | `requireAdmin` | **Yes** | Reset `webPushEnabled = true` and clear all topic overrides |
| `GET /api/v1/auth/me/notifications/preferences` | `requireAuth` | No | Read caller's role-filtered notification topics, effective modes, policy ceilings, and capability state |
| `PUT /api/v1/auth/me/notifications/preferences` | `requireAuth` | No *(follower-safe)* | Update caller's per-topic overrides (partial map; `null` clears an override to inherit policy) |
| `POST /api/v1/auth/me/notifications/preferences/reset` | `requireAuth` | No *(follower-safe)* | Clear all per-account notification overrides for caller |
| `GET /api/v1/auth/me/push-subscriptions` *(updated)* | `requireAuth` | No | Add nullable `disabledReason`; always return `subscriptions` for interactive accounts |

### 7.2 Request & Response Schemas

**Admin Policy Response (`AdminNotificationPolicyResponse`):**
```json
{
  "webPush": {
    "envEnabled": true,
    "encryptionKeyConfigured": true,
    "policyEnabled": true,
    "effectiveEnabled": true,
    "disabledReason": null,
    "subject": "mailto:notifications@miru.hononeko.app"
  },
  "hasCustomizations": true,
  "updatedAtMs": 1767019200000,
  "topics": [
    {
      "topic": "media_requests_pending",
      "category": "requests",
      "group": "alerts",
      "audience": "admin",
      "supportedModes": ["off", "in_app", "in_app_and_push"],
      "defaultMode": "in_app_and_push",
      "policyMode": "in_app_and_push",
      "customized": false,
      "capabilityGate": "media_requests",
      "featureActive": true
    }
  ]
}
```

**Admin Policy Update Request (`UpdateAdminNotificationPolicyRequest`):**
```json
{
  "webPushEnabled": true,
  "topics": {
    "media_requests_auto_approved": "in_app",
    "media_requests_available": "off"
  }
}
```
- **DTO & OpenAPI schema alignment (`OpenApiSchemaParityValidator` + `MiruJson`):** Declare `val webPushEnabled: Boolean? = null` and `val topics: Map<String, String>? = null` (plain `String` values rather than `@Serializable` enum, matching `UpdateUserPreferencesRequest`, so invalid strings produce structured `400 ValidationError` `fieldErrors` instead of raw Ktor `SerializationException`). In `openapi.yaml`, map `topics` with `nullable: true` and `additionalProperties: { $ref: '#/components/schemas/NotificationDeliveryMode' }`, and register `NotificationDeliveryMode` in `OpenApiRouteParityTest`'s `wireValueEnums` map.
- Partial updates: omitting `webPushEnabled` keeps current value; omitting a topic keeps its current value.
- Rejects unknown topic keys or modes not in `descriptor.supportedModes` (e.g., `"in_app_and_push"` for `scheduled_tasks_completed`) with `400 ValidationError` (`fieldErrors`).
- Rejects empty requests (both `webPushEnabled == null` and `topics == null`, or `webPushEnabled == null` and `topics.isEmpty()`) with `400 ValidationError`.

**Account Notification Preferences Response (`AccountNotificationPreferencesResponse`):**
```json
{
  "webPushAvailable": true,
  "webPushPolicyEnabled": true,
  "webPushDisabledReason": null,
  "hasCustomizations": true,
  "updatedAtMs": 1767019200000,
  "topics": [
    {
      "topic": "media_requests_available",
      "category": "requests",
      "group": "alerts",
      "audience": "all_users",
      "supportedModes": ["off", "in_app", "in_app_and_push"],
      "policyMode": "in_app_and_push",
      "savedMode": "in_app",
      "effectiveMode": "in_app",
      "clampedByPolicy": false,
      "disabledByPolicy": false,
      "capabilityGate": "media_requests",
      "featureActive": true
    }
  ]
}
```

**Account Preferences Update Request (`UpdateAccountNotificationPreferencesRequest`):**
```json
{
  "topics": {
    "media_requests_available": "in_app",
    "media_requests_auto_approved": null
  }
}
```
- **DTO & OpenAPI schema alignment (`OpenApiSchemaParityValidator`):** Declare `val topics: Map<String, String?>` (required non-null map with nullable string values). In `openapi.yaml`, mark `topics` `required` (`nullable: false`) with `additionalProperties: { allOf: [{ $ref: '#/components/schemas/NotificationDeliveryMode' }], nullable: true }` (Form 2 explicitly supported by `OpenApiSchemaParityValidator.normalizeSchema` and generating `Record<string, NotificationDeliveryMode | null>` via `openapi-typescript`).
- **Role enforcement:** For `MiruRole.USER`, any topic whose `audience != ALL_USERS` is rejected with `400 ValidationError` (exact same error shape as an unknown topic key — does not enumerate admin topics).
- **Static vs. dynamic ceiling errors:**
  - Unknown topic keys, invalid mode strings, empty `topics` map, or modes outside `descriptor.supportedModes` → `400 ValidationError` (`fieldErrors`).
  - Valid supported mode that exceeds the topic's current **admin `policyMode`** (e.g., race where an admin lowered a topic from `in_app_and_push` to `in_app` while the user's Settings tab was open) → **`409 Conflict`** (`MiruError.Conflict`) so the frontend cleanly detects policy drift, refetches `GET /api/v1/auth/me/notifications/preferences`, and refreshes the clamped control with a calm status notice.
- **Clearing an override:** Passing `null` for a topic deletes the account's override row so it inherits `policyMode` again.
- **`AUTH_MODE=none` & `API_KEY` sessions:**
  - In `AUTH_MODE=none`, the persisted `ADMIN` row (`system-noauth-admin` or promoted admin) backs both admin policy and personal preferences identically to `LOCAL`/`OIDC`.
  - Authenticated `API_KEY` sessions can call `GET`/`PUT` on their owning account's notification preferences (consistent with `/api/v1/auth/me/preferences`), while Web Push subscription endpoints remain restricted to interactive browser sessions (`interactiveAccountIdOrNull()`).

### 7.3 Capability-Active Resolution (`NotificationCapabilityContext`)

Both services evaluate `featureActive` dynamically using existing read-only ports (no new caches needed):
- `NONE` → always `true`.
- `SQLITE_BACKUPS` → `databaseBackupService.isSupported`.
- `MEDIA_REQUESTS`:
  - **Active source check (`hasActiveRequestSource`):** `canonicalRequestSourceRegistry.listSources()` contains at least one source whose per-source `media_request_source_settings.sync_enabled` is not `false` (note: `CompositeCanonicalSourceRegistries` only includes Seerr when it is BOTH feature-flagged AND configured+enabled in `external_integrations`, avoiding false positives when `ENABLE_SEERR_INTEGRATION=true` is set without configuring Seerr).
  - Used directly as `featureActive` for both User Settings (so `USER` accounts do not see a dead toggle on unconfigured/paused installs) and Admin Policy (where Admins still see the row with a muted *"Inactive"* tag so they can pre-configure policy before connecting Seerr/Silo).
- `REPORTED_ISSUES` → `canonicalIssueSourceRegistry.listSources()` is non-empty (same active-source accuracy for `USER`/`ADMIN`, with Admin Policy still exposing the row with an *"Inactive"* tag for pre-configuration).

> **Important:** `featureActive` is strictly a **UI visibility/context hint**. Admin Policy still allows configuring any topic via API, and `PolicyEnforcingNotificationEmitter` never gates enforcement on `featureActive`.

---

## 8. Frontend UX Architecture & Parity Fixes (`web/`)

### 8.1 Dedicated `/settings#notifications` Tab (`SettingsNotificationsPanel.svelte`)

Update `web/src/routes/settings/+page.svelte` to expose four sections: `Preferences` · `Notifications` (`Bell`) · `Account` · `Security` (omitting `Security` in `AUTH_MODE=none`, preserving `?tab=` / `#hash` URL sync). Extract the existing Notifications block out of `SettingsPreferencesPanel.svelte` into a focused `SettingsNotificationsPanel.svelte` (registering `inlineScope = 'settings:notifications'`).

**Card 1 — This Device & Push Subscriptions:**
- **Device toggle:** *"Browser notifications on this device"* (`Switch`, bound to `browserNotificationsStore`).
- **Role-aware copy:**
  - `USER`: *"Show OS alerts on this device when your requested titles become available — even when the installed PWA is closed."* (adapts to *"while Miru is in a hidden tab"* when Web Push is unavailable).
  - `ADMIN`: *"Show OS alerts on this device for requests, reported issues, and background tasks — even when the installed PWA is closed."*
- **Explicit `disabledReason` hint:** When `webPushDisabledReason` is `admin_policy_disabled`, `env_disabled`, or `encryption_key_missing`, show a calm helper line explaining that closed-PWA Web Push is off while hidden-tab alerts still work when Miru is open.
- **Test action:** Existing **Send test** button when active (now deep-linking back to `/settings#notifications`).
- **Registered push devices list:** Rendered whenever `subscriptions.length > 0` (even if Web Push was subsequently disabled, so users can clean up old devices):
  - Displays a friendly parsed browser/OS label from `userAgent` (helper `formatPushDeviceLabel(userAgent)`, e.g. *"Safari on iOS"*, *"Chrome on Linux"*, fallback *"Browser device"*), a **`This device`** `Tag` (matching `sha256Hex(currentSubscription.endpoint) === sub.endpointHash`), `Last delivered` (or `Added`) `<Timestamp>`, and a **Remove** button calling `DELETE /api/v1/auth/me/push-subscriptions/{id}`.
  - Removing the current device also unsubscribes locally via `browserNotificationsStore` and updates toggle state cleanly.
  - Handles `503` (follower standby) cleanly with an inline error notice.

**Card 2 — Notification Preferences (All Devices):**
- Instant-save `SegmentedControl` per topic (`Off` / `In-app` / `In-app + Push`, or `Off` / `In-app` when `supportedModes` excludes push), with optimistic UI update, serialized writes, rollback + inline error banner on failure, and a **Reset to defaults** button shown whenever `hasCustomizations == true`.
- **For `USER`:**
  - Shows only `ALL_USERS` topics where `featureActive == true`.
  - If `disabledByPolicy == true`, shows a calm *"Disabled by server administrator"* note rather than an interactive toggle.
  - If no topics are active on this server, shows a clean `EmptyState` (*"No notification events are active on this server yet"*).
- **For `ADMIN`:**
  - Header includes a compact ghost link *"Server policy →"* (`/admin#notifications`).
  - Splits topics cleanly into **Alerts & Activity** (`group == 'alerts'`) and **Background Actions** (`group == 'actions'`), omitting topics where `featureActive == false && !customized && policyMode == defaultMode` (e.g., hiding SQLite Backup rows on PostgreSQL installs unless customized).
  - Options above `policyMode` pass `disabled: true` on `SegmentOption` (natively supported by `SegmentedControl.svelte`, while keeping `value={effectiveMode}` on an enabled option so the animated pill indicator renders cleanly), paired with a concise *"Limited to In-app by server policy"* note.
  - When `disabledByPolicy == true` (`policyMode == 'off'`), render a static read-only `Tag` (*"Off · Disabled by policy"*) instead of an all-disabled `SegmentedControl` so focus order and visual hierarchy stay crisp.
  - On `409 Conflict` from `PUT /api/v1/auth/me/notifications/preferences` (stale-policy race), automatically refetch preferences and show a calm status notice that server policy changed.

### 8.2 Dedicated `/admin#notifications` Tab (`AdminNotificationsPanel.svelte`)

Add `{ id: 'notifications', href: '/admin#notifications', label: 'Notifications', icon: Bell }` to `ADMIN_SECTIONS` in `web/src/lib/admin/sections.ts` (placed right before `Webhooks`), lazy-loaded in `web/src/routes/admin/+page.svelte` via `createLazyComponent`. (`SegmentedControl.svelte` already implements horizontal scroll + edge fades + chevron controls for overflow on narrower desktop viewports, and mobile already uses a `Select` dropdown.)

**Card 1 — Web Push Delivery (VAPID):**
- Runtime `Switch`: **Enable Web Push for closed & mobile PWAs**.
- Disabled with an explicit status `Tag` + explanation when `envEnabled == false` (*"Disabled via `WEB_PUSH_ENABLED=false`"*) or `encryptionKeyConfigured == false` (*"Requires `MIRU_ENCRYPTION_KEY`"*).
- Displays configured VAPID `subject` in monospace muted text when enabled.

**Card 2 — Issuance Policy by Event:**
- Subtitle clarifies the single-ceiling semantics clearly: *"Set the maximum delivery mode Miru may issue for each event. Accounts inherit these settings automatically and can opt out or narrow them in personal settings."*
- Cross-links: **Your personal preferences** (`/settings#notifications`) and **External webhooks** (`/admin#webhooks`).
- Grouped cleanly into:
  1. **Viewer Notifications** (`audience == 'all_users'` — e.g., *Requested title available*, with helper text noting admins can turn this `Off` when Seerr/Silo already emails or pushes viewers).
  2. **Admin Alerts & Activity** (`audience == 'admin' && group == 'alerts'`).
  3. **Admin Background Actions** (`audience == 'admin' && group == 'actions'`).
- Instant-save `SegmentedControl` per row (`Off` / `In-app` / `In-app + Push`, or `Off` / `In-app`) + **Reset to defaults** button when `hasCustomizations == true`.
- Topics whose `featureActive == false` remain configurable in Admin Policy (with a muted *"Inactive"* tag, e.g., when Seerr isn't connected yet) — except `SQLITE_BACKUPS` on PostgreSQL deployments where backups are structurally unsupported and cleanly hidden.

### 8.3 `/requests` `inlineScope` Parity

- `web/src/routes/requests/+page.svelte` calls `toastsStore.registerInlineScope('requests:queue')` inside `$effect` (mirroring `web/src/routes/issues/+page.svelte`), suppressing duplicate floating toasts while the admin is already triaging `/requests`.

---

## 9. Module Boundaries, Observability & Verification Plan

### 9.1 Disjoint 10-Module Package Placement (`ALLOWED_SPLIT_PACKAGES = emptyMap()`)

| Gradle Module | Package | New / Updated Files |
|---|---|---|
| `:miru-core` | `app.hononeko.miru.notification` | `NotificationChannel.kt` (extend with `NotificationDeliveryMode`, `NotificationAudience`, `NotificationTopicGroup`, `NotificationCapabilityGate`, `NotificationTopic`, `NotificationTopicDescriptor`, `NotificationCatalog` topic mappings), `UserNotification.kt` (`topic` field), `NotificationDeliveryPolicyEvaluator.kt` |
| `:miru-core` | `app.hononeko.miru.persistence.model` | `NotificationPersistenceModels.kt` (`NotificationPolicySettingsRecord`, `NotificationTopicPolicyRecord`, `AccountNotificationPreferenceRecord`, `NotificationPolicySnapshot`) |
| `:miru-core` | `app.hononeko.miru.persistence.repository` | `NotificationPolicyRepository.kt`, `AccountNotificationPreferencesRepository.kt`, `CachingNotificationPolicyRepository.kt`, `CachingAccountNotificationPreferencesRepository.kt` |
| `:miru-core` | `app.hononeko.miru.scheduler` | `ScheduledJobModels.kt` (`notifyAdminsOnAutomatedFailure`) |
| `:miru-runtime` | `app.hononeko.miru.scheduler.engine` | `ScheduledJobService.kt` (`onAutomatedJobFailed` + transition guard) |
| `:miru-services` | `app.hononeko.miru.notification.engine` | `PolicyEnforcingNotificationEmitter.kt`, `WebPushDispatcher.kt` (dynamic `disabledReason` check + `/settings#notifications` test link) |
| `:miru-services` | `app.hononeko.miru.service` | `NotificationPolicyService.kt`, `AccountNotificationPreferencesService.kt`, `WebPushService.kt` (`WebPushDisabledReason`, dynamic policy check, always return `subscriptions`), `MediaRequestNotifications.kt` (split pending/auto-approved bursts + `inlineScope = "requests:queue"`) |
| `:miru-persistence` | `app.hononeko.miru.persistence.table` | `NotificationTables.kt` |
| `:miru-persistence` | `app.hononeko.miru.persistence.exposed` | `ExposedNotificationPolicyRepository.kt`, `ExposedAccountNotificationPreferencesRepository.kt` |
| `:miru-persistence` | `db/migration/{sqlite,postgres}` | `V<N>__notification_policy_and_preferences.sql` |
| `:miru-api` | `app.hononeko.miru.http` | `NotificationRoutes.kt`, `NotificationDtos.kt`, `WebPushRoutes.kt` (`disabledReason`), `miru-api/src/main/resources/openapi/openapi.yaml` |
| `:miru-app` | `app.hononeko.miru.runtime`, `scheduler.builtin`, `metrics` | `PersistenceRuntime.kt`, `CoreRuntime.kt`, `RouteDependencyBundles.kt`, `Application.kt`, `BuiltInScheduledJobs.kt`, `SystemAndBackupMetricsBinder.kt` |
| `web/` | `src/lib/components/miru/`, `src/lib/notifications/`, `src/lib/admin/`, `src/routes/` | `SettingsNotificationsPanel.svelte`, `AdminNotificationsPanel.svelte`, `notificationCatalog.ts`, `pushDeviceLabel.ts`, `browserNotifications.svelte.ts` (`subscriptions` + `removeSubscription` + `disabledReason`), `SettingsPreferencesPanel.svelte`, `settings/+page.svelte`, `admin/sections.ts`, `admin/+page.svelte`, `requests/+page.svelte` |

### 9.2 Observability (Bounded-Cardinality Metrics & Logs)

Add bounded counters (no `accountId` or dynamic labels):
- `miru_user_notifications_routed_total{topic="<topic>",outcome="delivered|suppressed_policy|suppressed_preference|dropped_error|dropped_overflow"}` (cardinality: `11 × 5 = 55`).
- Structured logs at `DEBUG` for policy/preference suppressions (with `kv("topic", ...)`, never logging notification titles/PII) and `WARN` for DB-error fail-closed drops or queue overflow drops.

### 9.3 Verification Plan

- **Backend unit tests (Kotest, `>= 80%` changed-line Kover coverage):**
  - `NotificationCatalogTest` & `NotificationDeliveryPolicyEvaluatorTest`: exhaustive `UserNotificationKind` → `NotificationTopic` coverage, monotonic clamping, non-destructive ceiling lowering/raising, producer `IN_APP_ONLY` preservation.
  - `PolicyEnforcingNotificationEmitterTest`: delivered vs. suppressed by policy vs. suppressed by user pref, fail-closed on DB `Left`, queue drain on stop.
  - `NotificationPolicyServiceTest` & `AccountNotificationPreferencesServiceTest`: validation errors, role isolation (`USER` rejected on `ADMIN` topics), ceiling enforcement, sparse reset, capability-active hints.
  - `WebPushServiceTest` & `WebPushDispatcherTest`: runtime `webPushEnabled` toggle without restart, `disabledReason` precedence, subscriptions still returned when disabled, `/settings#notifications` test link.
  - `ScheduledJobServiceTest`: automated failure transition guard (alerts once on healthy → failed, stays quiet on consecutive failures, re-alerts after recovery, ignores `MANUAL` runs and `notifyAdminsOnAutomatedFailure = false` jobs, prevents DB-outage storms).
  - `MediaRequestServicesTest`: split pending vs. auto-approved burst coalescing + `inlineScope = "requests:queue"`.
  - `NotificationRoutesTest`, `OpenApiRouteParityTest`, `ArchitectureBoundaryTest`.
- **Dual-DB persistence contract tests (`./gradlew integrationTest`):**
  - Shared `NotificationPolicyContractSpec` running against both SQLite and PostgreSQL Testcontainers (singleton settings, sparse topic policy upsert/delete/reset, account preference upsert/delete/reset, `ON DELETE CASCADE` on account removal, `CHECK` constraint rejection, caching bypass in HA).
- **Frontend tests & E2E (`web/`):**
  - Vitest specs: `SettingsNotificationsPanel.test.ts` (role-aware copy, `USER` vs. `ADMIN` topic visibility, policy-clamped controls, registered devices list & revoke, optimistic rollback), `AdminNotificationsPanel.test.ts` (runtime Web Push toggle, disabled env states, policy edits & reset), `browserNotifications.svelte.test.ts`, `settings.page.test.ts`, `admin.sections.test.ts`.
  - Playwright E2E + WCAG 2.2 AA (`web/e2e/notifications.spec.ts` + `accessibility.spec.ts`): admin sets `media_requests_available = off` → regular user sees it disabled by policy; admin restores `in_app_and_push` → user narrows to `in_app` and persists across reload; device push UI & keyboard navigation across `/settings#notifications` and `/admin#notifications`.

### 9.4 Recommended Delivery Slices

1. **Slice 1 (Backend, Persistence, API & Parity Core):** `NotificationTopic` catalog, `V<N>` dual-DB migration + Exposed/caching repos, `NotificationDeliveryPolicyEvaluator`, `PolicyEnforcingNotificationEmitter`, `NotificationPolicyService`, `AccountNotificationPreferencesService`, dynamic runtime `WebPushService`/`WebPushDispatcher` toggle + `disabledReason`, transition-only automated job failure alerts, split media-request burst coalescing + `inlineScope = "requests:queue"`, `NotificationRoutes` + OpenAPI (`schema.d.ts` regenerated), full Kotest & PostgreSQL integration tests.
2. **Slice 2 (Frontend UX, Device Management & E2E):** `/settings#notifications` tab (`SettingsNotificationsPanel.svelte` with registered push devices list + revoke, role-aware copy, capability/policy-scoped per-topic matrix), `/admin#notifications` tab (`AdminNotificationsPanel.svelte`), `/requests` `inlineScope` registration, Vitest + Playwright E2E + WCAG 2.2 AA checks.
