# Domain: Frontend Web App (`web/`)

Scope: SvelteKit 5 static PWA served by Miru (or Vite dev proxy to `MIRU_API_URL`, default
`http://localhost:8080`). SPA-only (`ssr = false`, `prerender = false` in `web/src/routes/+layout.ts`),
built with `@sveltejs/adapter-static` (`fallback: 'index.html'`, `precompress: true`), Tailwind CSS,
Bits UI, and Bun (`web/package.json`). Behavioral rules (Runes, Bits UI, `$components/ui`
containment) live in `web/AGENTS.md`; Impeccable-vetted CSS/UI craft guidelines live in
`web/UI_GUIDELINES.md`; product & visual contracts live in `PRODUCT.md` and `DESIGN.md`
(with Impeccable metadata under `.impeccable`).

## Path Aliases & Generated API Layer

Defined in `web/vite.config.ts` (`tsconfig` in `web/tsconfig.json`):
- `$lib` -> `web/src/lib`
- `$components` -> `web/src/lib/components`
- `$api` -> `web/src/lib/api`
- `$stores` -> `web/src/lib/stores`
- `$testing` -> `web/src/testing` (test-only helpers such as `web/src/testing/testCredentials.ts`)

| File | Role |
|---|---|
| `web/src/lib/api/schema.d.ts` | Generated from `miru-api/src/main/resources/openapi/openapi.yaml` via `bun run api:gen`; CI enforces sync with `bun run api:check` |
| `web/src/lib/api/client.ts` | Typed `openapi-fetch` `api` client (`credentials: 'include'`), `unwrap()`, `MiruApiError` (parses RFC 7807 `ProblemDetails`) |
| `web/src/lib/api/types.ts` | Convenient domain type aliases re-exported from `schema.d.ts` |

## Routes (`web/src/routes/`)

| Route | File | Access | Purpose & Key Stores/Components |
|---|---|---|---|
| Shell | `web/src/routes/+layout.svelte` | All | Bootstraps `authStore`, `capabilitiesStore`, `preferencesStore`, `serversStore`, `streamsStore`; auth redirect guard; mounts `AppShell` |
| Error | `web/src/routes/+error.svelte` | All | Accessible fallback error boundary for 404s and failed route loads/chunks with reload and Live Activity recovery actions |
| Dashboard | `web/src/routes/+page.svelte` | Auth | Live streams (`streamsStore` SSE with capability-filtered `visibleStreams` & `computeStreamBandwidthTotals`, splitting video `StreamCard` and music `MusicStreamCard` sections over shared `useStreamCardState.svelte.ts`, `smoothProgress.svelte.ts`, and stream diagnostics/termination subcomponents), `LiveSummaryCard`, `RecentlyWatchedPanel`, `PersonalHighlightsPeek`, `TerminateStreamSheet`, `terminationsStore`, `ServerFilterBar` |
| History | `web/src/routes/history/+page.svelte` | Auth | `HistoryAnalyticsSection` (`Overview metrics`, `DailyActivityPanel`, `TopWatchedPanel`, `ClientsCodecsPanel`, `TranscodeCausesPanel`, `ViewingHeatmap`) coordinated with `HistoryFilterState.svelte.ts` (unidirectional URL sync & `$derived` overview range) and `HistoryPlayLog` (`#playback-log` searchable/filterable/sortable paginated log, `PlayRow`, `PlayDetailContent` drawer & `?media=` deep-links) |
| Media link | `web/src/routes/info/+page.svelte` | Auth | Validates Seerr/Tautulli `?rating_key=` deep-link and redirects to `/history?media=...` |
| Libraries | `web/src/routes/libraries/+page.svelte` | Auth | Library sections list & overview (`LibrariesOverviewSection`, `LibrariesHygieneCard`, `LibrariesStorageRoiCard`, `LibrariesRecentGrid`), manual sync trigger (`ADMIN`), `LibrarySectionDetail`, conditional `RequestFunnelPanel` & `ZombieRequestsPanel` tabs (`ADMIN` + `capabilitiesStore.seerrIntegrationEnabled \|\| serversStore.hasMediaRequestServer`) |
| Requests | `web/src/routes/requests/+page.svelte` | `ADMIN` | Unified cross-source media requests triage queue (`Needs Approval`, `In Progress`, `Failed`, `Completed & Closed`, `All`) with live deduplicated counts, source/media-type/search/sort filters, manual sync trigger, inline Approve/Decline/Retry/Cancel controls (`requests/RequestRowCard`, `requests/RequestActionControls`), and URL-synced `?request=` detail drawer (`requests/RequestDetailSheet`) |
| Issues | `web/src/routes/issues/+page.svelte` | `ADMIN` | Unified cross-source reported media & playback issues queue (`Open`, `Resolved`, `Dismissed`, `All`) with live deduplicated counts, source/server/category/search/sort filters, manual sync trigger, calm `COUNTS_ONLY`/unconfigured source callouts, and URL-synced `?issue=` detail drawer (`issues/IssueRowCard`, `issues/IssueDetailSheet`, `issues/IssueDiagnosticsSection`, `issues/issueHelpers`) |
| Library detail | `web/src/routes/libraries/[key]/+page.svelte` | Auth | Direct route for a library section's growth stats, recent items, and stale-media cleanup (`ADMIN`) |
| Library bundle detail | `web/src/routes/libraries/bundles/[id]/+page.svelte` | Auth | Direct route for a cross-server library bundle's deduplicated overview, server watch contribution (`ADMIN`), Storage ROI (`ADMIN`), recent items, and stale-media cleanup (`ADMIN`) |
| Users | `web/src/routes/users/+page.svelte` | `ADMIN` | Unified People & Access directory merging linked viewers, media-only viewers, unclaimed cross-server profiles, and unlinked Miru accounts; Miru role, Unclaimed & `Tracking off` badges, access, `?tracking=ignored` & server filters, unlinked tracking toggle, `IgnoreTrackingConfirmDialog`, `CreateAccountSheet`, `CreateUnclaimedProfileSheet`, `ManageAccountSheet`, `LinkMediaUserSheet` |
| User detail | `web/src/routes/users/[id]/+page.svelte` | Auth (self or `ADMIN`) | Per-user stats, daily plays, recent plays, Miru role & `Tracking off` badges, per-server live-tracking controls & `IgnoreTrackingConfirmDialog` (`ADMIN`), `UserNameEditor`, `ManageAccountSheet`/`LinkMediaUserSheet` (`ADMIN`), `WrappedSection` |
| Wrapped | `web/src/routes/wrapped/+page.svelte` | Auth | All-servers aggregated Year in Review visible exclusively during Dec 1 – Jan 7 (`wrappedSeason.ts`), with unified Highlights & Patterns deck, admin My Review / Server-wide scope toggle, and `?userId=` / `?year=` deep-links (`BarChart`, `KpiCard`, `WrappedPatternIcon`); accessible from the seasonal sidebar link on desktop/tablet (`AppShell.svelte`) and Profile / Manage sheet on mobile |
| Profile | `web/src/routes/profile/+page.svelte` | Auth / None | Personal Hub (including the persisted admin in `AUTH_MODE=none`): identity header (avatar, display name, role badge, linked profile count, and `Settings` link to `/settings`), calendar-gated Timely Personal Highlights card (`/api/v1/stats/highlights/current`, titled "Highlights & Patterns" year-round and overridden by seasonal/holiday titles like "Festive Season", decoupled from Year in Review, with per-window "Show on Live Activity" restore), conditional `PersonalRequestsCard` (`/api/v1/stats/request-funnel/me`, gated on `capabilitiesStore.seerrIntegrationEnabled`, linked media profiles, and `hasAnyRequests`), and tailored empty/onboarding states (including `ManageAccountSheet` launcher for unlinked admins) |
| Settings | `web/src/routes/settings/+page.svelte` | Auth / None | Personal Settings & Preferences with URL-synced `#preferences` / `#notifications` / `#account` / `#security` tabs (`SegmentedControl`, `BackLink` to `/profile`; `#security` omitted in `AUTH_MODE=none`): `SettingsPreferencesPanel` (instant-save Appearance & Motion and Display & Analytics cards with live timestamp preview), `SettingsNotificationsPanel` (device browser alerts & Web Push opt-in, registered push devices list & revoke, role/capability/policy-scoped per-topic preferences with 409 policy-drift refresh), `SettingsAccountPanel` (avatar dropzone, display name, Media Server Links with `ManageAccountSheet` for admins), and `SettingsSecurityPanel` (local password change / SSO notice + `SignOutConfirmation` with cross-tab unsaved-changes warning) |
| Admin | `web/src/routes/admin/+page.svelte` | `ADMIN` | URL-synced tabbed coordinator (`Servers`, `API Keys`, `Guardrails`, `Notifications` [gated on `notificationsEnabled`], `Webhooks`, `Integrations` [visible when `seerrIntegrationEnabled` or capability-bearing server connected], `Tasks`, `Backups`, `Import`; legacy `#accounts`/`?section=accounts` redirects to `/users`): delegates to `admin/AdminServersPanel` (`AddServerModal` + `add-server/` flows, `ExcludedLibrariesModal`, `LibraryBundlesPanel`, system status & release notes), `admin/AdminApiKeysPanel`, `admin/AdminGuardrailsPanel`, `AdminNotificationsPanel`, `WebhooksPanel`, `IntegrationsPanel` (`integrations/SeerrIntegrationCard` + `integrations/ServerIntegrationCard`), `ScheduledTasksPanel`, `BackupsPanel`, and `admin/AdminImportRouterPanel` (Media Server, Tautulli, Tracearr, & Deduplicate lazy panels) |
| Login | `web/src/routes/login/+page.svelte` | Public | Local login + OIDC SSO redirect button |
| Setup | `web/src/routes/setup/+page.svelte` | Public (first-run) | Initial local admin account creation when `setupRequired` is true |

## Reactive Stores (`web/src/lib/stores/`)

| Store File | Responsibility |
|---|---|
| `web/src/lib/stores/auth.svelte.ts` | Auth provider discovery, current `principal`, login/setup/logout state |
| `web/src/lib/stores/capabilities.svelte.ts` | Authenticated `/api/v1/system/capabilities` feature-flag discovery (`seerrIntegration`, `tautulliCompatApi`, `music`, `liveTv`, `notifications`, `mediaRequests`, `reportedIssues`, `mediaRequestTriage`), fail-closed defaults & logout reset |
| `web/src/lib/stores/streams.svelte.ts` | `EventSource` client for `/api/v1/streams/events` with stall detection, backoff, capability-filtered `visibleStreams` & `computeStreamBandwidthTotals` selectors, live `streams` state, `server_status` listener dispatch, and `user_notification` cursor replay/dispatch |
| `web/src/lib/stores/servers.svelte.ts` | Live SSE `server_status` updates (`applyServers`) + 30s visibility-aware `/api/v1/servers` fallback poll; tracks `configuredServers` & `hasMultipleServers` |
| `web/src/lib/stores/preferences.svelte.ts` | Syncs user preferences (`/api/v1/auth/me/preferences`) with `localStorage` cache, optimistic instant-save (`updateImmediate`) for Appearance & Motion, and drives `themeStore` |
| `web/src/lib/stores/theme.svelte.ts` | `system`/`dark`/`light` mode + 8-preset `palette` resolution single-sourced from `web/src/lib/theme/paletteTokens.ts` (generated `paletteCatalog.generated.ts` -> `palettes.ts`, `web/src/lib/styles/palettes.css`, and anti-FOUC map in `web/src/app.html` verified via `bun run palettes:check`) synced to DOM (`data-palette`, `meta[name="theme-color"]`) |
| `web/src/lib/stores/mediaDetails.svelte.ts` | Global Bits UI Dialog modal & removed-media popover controller fetching `/api/v1/media/{ratingKey}` with proactive availability suppression and in-session 404 caching |
| `web/src/lib/stores/terminations.svelte.ts` | `TerminationTracker` & persistent `terminationsStore` singleton tracking accepted stream terminations until stopped or overdue (disposed in `resetSessionStores`) |
| `web/src/lib/stores/toasts.svelte.ts` | Session-scoped in-app toast queue with per-surface inline suppression (`registerInlineScope`), hover/focus/hidden-tab timer pause, `dedupeKey` coalescing, reload-safe seen-ID dedupe, SSE query invalidation, and background OS alert handoff (`$lib/notifications/browserNotifications.svelte.ts`) |
| `web/src/lib/stores/clock.svelte.ts` | Shared ref-counted 30s clock driving relative `<Timestamp>` updates without per-component timers |
| `web/src/lib/stores/sessionReset.ts` | Centralized session/store teardown (`resetSessionStores`) used by `+layout.svelte` and Vitest's global `afterEach` cleanup in `web/src/test-setup.ts` |

## Components, Helpers & PWA Shell

| Area | Path | Contents |
|---|---|---|
| Layout | `web/src/lib/components/layout` | `AppShell.svelte` (`DesktopSidebar`, `MobileNavBar`, `MobileManageSheet`, `KeyboardShortcutsModal`, `navTypes.ts`, `seasonalNav.css`; server status popover, `MediaDetailsModal`, `MediaUnavailablePopover`), `MiruLogo.svelte` |
| UI primitives | `web/src/lib/components/ui` | Exclusive `bits-ui` wrapper boundary (enforced by `bitsUiContainment.test.ts`): `Sheet` (drawer/center/`bare`, drag, dirty-guard), `Modal` (wrapper over `Sheet`), `ConfirmDialog`, `ConfirmPopover`, `ConfirmDestructiveButton`, `HoldToConfirmButton`, `Select`, `MultiSelect`, `DropdownMenu`, `ActionMenu`, `Popover`, `Tooltip`, `DatePicker`, `RangeTabs`, `SegmentedControl`, `Button`, `Switch`, `Checkbox`, `StatusBadge`, `Tag`, `Timestamp`, `EmptyState`, `Skeleton`, `PageHeader`, `BackLink`, `BackToTop`, `OverlayScrollbar`, `LazyLoadFallback`, `MiddleTruncate`, `ModeCrossfade`, `Toaster` (`popover="manual"` top-layer toast stack) |
| Stream & analytics widgets | `web/src/lib/components/miru` | Live streams (`StreamCard`, `MusicStreamCard`, `LiveSummaryCard`, `TerminateStreamSheet`, `StreamDiagnosticsList`), History & Analytics (`HistoryAnalyticsSection`, `HistoryPlayLog`, `PlaybackLogFilterBar`, `PlaybackLogQuickFilters`, `DailyActivityPanel`, `TopWatchedPanel`, `ViewingHeatmap`, `ClientsCodecsPanel`, `TranscodeCausesPanel`, `BarChart`, `KpiCard`, `WrappedSection`, `PersonalHighlightsPeek`) |
| Library, people & admin widgets | `web/src/lib/components/miru` | Libraries & Requests (`LibrariesOverviewSection`, `LibrarySectionDetail`, `LibraryBundleDetail`, `RequestFunnelPanel`, `PersonalRequestsCard`, `ZombieRequestsPanel`, `requests/`, `issues/`, `seerr/`), Media & People (`MediaDetailsModal`, `MediaDetailsIssuesCard`, `CreateAccountSheet`, `ManageAccountSheet`, `LinkMediaUserSheet`, `IgnoreTrackingConfirmDialog`), Admin & Settings (`admin/`, `AddServerModal` + `add-server/`, `AdminNotificationsPanel`, `WebhooksPanel`, `WebhookComposerModal`, `IntegrationsPanel`, `integrations/`, `ScheduledTasksPanel`, `BackupsPanel`, `*ImportPanel`, `DuplicateReconciliationPanel`, `imports/`, `notificationCatalog.ts`, `Settings*Panel`) |
| Query, cache & motion | `web/src/lib/query`, `web/src/lib` | `query/createMiruQuery.svelte.ts`, `query/createMiruPaginatedQuery.svelte.ts`, `query/queryRegistry.ts`, `query/queryKeys.ts`, `routeCache.ts` (principal-scoped SWR, prefix invalidation, `loadedImageUrls`), `lazyComponent.svelte.ts`, `asyncJobPoller.ts`, `asyncImportController.svelte.ts`, `userAccounts.svelte.ts`, `motion.ts`, `useStreamCardState.svelte.ts`, `smoothProgress.svelte.ts`, `history/HistoryFilterState.svelte.ts`, `web/src/lib/actions` (`searchShortcut.ts`, `sheetDrag.ts`, `smoothResize.ts`) |
| Providers, themes & formatters | `web/src/lib/providers`, `web/src/lib/theme`, `web/src/lib/format`, `web/src/lib` | `providers/core.ts` (lightweight runtime identity/capability metadata) + `providers/registry.ts` (full Admin onboarding catalog verified 1:1 against backend `MediaServerProviderCatalog` via `catalogParity.test.ts`), `theme/paletteTokens.ts` -> `paletteCatalog.generated.ts` (`palettes:gen` / `palettes:check`), `format/{datetime,filenames,numbers,streams}.ts`, `artwork.ts` (canonical width buckets), `avatarUpload.ts`, `mediaTypes.ts`, `admin/{sections,apiKeys,importSource}.ts`, `wrapped{Season,Ranking,Highlights}.ts`, `historySearchShorthand.ts`, `utils.ts`, plus domain helpers (`trackingIgnore.ts`, `tautulliUpload.ts`, `tracearrImport.ts`, `serverHistoryImport.ts`, `duplicateReconciliation.ts`, `requestFunnel.ts`, `storageRoi.ts`, `authRedirect.ts`, `viewport.ts`) |
| Notifications | `web/src/lib/notifications` | `browserNotifications.svelte.ts` (device-local opt-in OS Notification API, non-destructive VAPID `PushManager` Web Push subscribe/unsubscribe, registered device listing/revoke, `BroadcastChannel` multi-tab coordination & `ServiceWorkerRegistration.showNotification`), `pushDeviceLabel.ts` (User-Agent to friendly browser/OS device labels) |
| PWA & static | `web/src/service-worker.ts`, `web/src/hooks.client.ts`, `web/src/hooks.server.ts`, `web/static` | Offline app-shell caching (`miru-shell-${version}` precaches `/index.html` + static assets; `miru-immutable-${version}` precaches core boot chunks + non-`latin-ext` `.woff2` fonts and retains the 2 newest prior immutable caches so open older tabs do not 404 on lazy chunks; network-first navigation fallback; bypasses `/api/`, `/tautulli/`, `/healthz`, `/readyz`), `hooks.client.ts` one-shot chunk-load reload recovery, `hooks.server.ts` font preloading (`inter`/`montserrat` Latin `.woff2`), Web Push `push` & `notificationclick` handlers, `manifest.webmanifest`, icons |

## Frontend & E2E Tests

- **Unit/component tests:** Vitest (`happy-dom`) colocated as `*.test.ts` beside stores, helpers, components, and routes (`cd web && bun run test`).
- **Playwright E2E (`web/e2e/`, `web/playwright.config.ts`):** Includes `web/e2e/accessibility.spec.ts` (WCAG 2.2 AA), `web/e2e/requests.spec.ts` (unified requests queue, triage, analytics & RBAC), `web/e2e/issues.spec.ts` (reported issues queue, detail drawer, MediaDetails card & RBAC), and `web/e2e/notifications.spec.ts` (admin notification policy, viewer preference clamping & 409 drift recovery, push device revoke, & keyboard navigation). Boots the real `miru-app/build/libs/miru-all.jar` serving `web/build` via `web/e2e/helpers/miru-server.ts` against mock Plex (`mock-plex.ts`), Jellyfin (`mock-jellyfin.ts`), Seerr (`mock-seerr.ts`), OIDC (`mock-oidc.ts`), and Tautulli SQLite fixtures (`tautulli-fixture.ts`).

## Local Dev Server

When asked to start a local dev server:

1. Rebuild `miru-app/build/libs/miru-all.jar` (`./gradlew shadowJar`) if missing or stale after backend changes.
2. Copy `miru-app/build/libs/miru-all.jar` to `/tmp/miru-dev.jar` (prevents Gradle rebuilds from overwriting the running JAR) and start on `http://127.0.0.1:8080` with `AUTH_MODE=none`, a `>= 32`-char dev `MIRU_ENCRYPTION_KEY`, and an isolated SQLite DB:
   `cp miru-app/build/libs/miru-all.jar /tmp/miru-dev.jar && AUTH_MODE=none MIRU_ENCRYPTION_KEY=dev-local-encryption-key-32-chars-min DB_SQLITE_PATH=./data/dev-miru.db java -jar /tmp/miru-dev.jar`
3. Start Vite HMR on `http://127.0.0.1:5173`: `cd web && bun run dev -- --host 127.0.0.1 --port 5173`.
4. Verify `http://127.0.0.1:8080/healthz` and `http://127.0.0.1:5173/` respond before reporting URLs.