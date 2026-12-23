# Domain: Frontend Web App (`web/`)

Scope: SvelteKit 5 static PWA served by Miru (or Vite dev proxy to `MIRU_API_URL`, default
`http://localhost:8080`). SPA-only (`ssr = false`, `prerender = false` in `web/src/routes/+layout.ts`),
built with `@sveltejs/adapter-static` (`fallback: 'index.html'`, `precompress: true`), Tailwind CSS,
Bits UI, and Bun (`web/package.json`). Product & visual design contracts live in `PRODUCT.md` and
`DESIGN.md` (with Impeccable metadata under `.impeccable`).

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
| Dashboard | `web/src/routes/+page.svelte` | Auth | Live streams (`streamsStore` SSE, splitting video `StreamCard` and music `MusicStreamCard` sections), `LiveSummaryCard`, `RecentlyWatchedPanel` (last 6 plays with posters), `PersonalHighlightsPeek` (quiet per-window dismissible 1–3 card strip), `TerminateStreamSheet`, `ServerFilterBar` |
| History | `web/src/routes/history/+page.svelte` | Auth | `HistoryAnalyticsSection` (`Overview metrics`, `DailyActivityPanel`, `TopWatchedPanel`, `ClientsCodecsPanel`, `TranscodeCausesPanel`, `ViewingHeatmap`) followed by `#playback-log` searchable/filterable/sortable paginated playback log (incl. heatmap hour, transcode-cause/player/platform drill-down chips & `?media=` deep-links), `PlayRow`, `PlayDetailContent` drawer |
| Media link | `web/src/routes/info/+page.svelte` | Auth | Validates Seerr/Tautulli `?rating_key=` deep-link and redirects to `/history?media=...` |
| Libraries | `web/src/routes/libraries/+page.svelte` | Auth | Library sections list, manual sync trigger (`ADMIN`), `LibrarySectionDetail`, conditional `RequestFunnelPanel` & `ZombieRequestsPanel` tabs (`ADMIN` + `capabilitiesStore.seerrIntegrationEnabled`) |
| Library detail | `web/src/routes/libraries/[key]/+page.svelte` | Auth | Direct route for a library section's growth stats, recent items, and stale-media cleanup (`ADMIN`) |
| Library bundle detail | `web/src/routes/libraries/bundles/[id]/+page.svelte` | Auth | Direct route for a cross-server library bundle's deduplicated overview, server watch contribution (`ADMIN`), Storage ROI (`ADMIN`), recent items, and stale-media cleanup (`ADMIN`) |
| Users | `web/src/routes/users/+page.svelte` | `ADMIN` | Unified People & Access directory merging linked viewers, media-only viewers, unclaimed cross-server profiles, and unlinked Miru accounts; Miru role & Unclaimed badges, access & server filters, `CreateAccountSheet`, `CreateUnclaimedProfileSheet`, `ManageAccountSheet`, `LinkMediaUserSheet` |
| User detail | `web/src/routes/users/[id]/+page.svelte` | Auth (self or `ADMIN`) | Per-user stats, daily plays, recent plays, Miru role badge, `UserNameEditor`, `ManageAccountSheet`/`LinkMediaUserSheet` (`ADMIN`), `WrappedSection` |
| Wrapped | `web/src/routes/wrapped/+page.svelte` | Auth | All-servers aggregated Year in Review visible exclusively during Dec 1 – Jan 7 (`wrappedSeason.ts`), with unified Highlights & Patterns deck, admin My Review / Server-wide scope toggle, and `?userId=` / `?year=` deep-links (`BarChart`, `KpiCard`, `WrappedPatternIcon`); accessible from the seasonal sidebar link on desktop/tablet and compact seasonal header button on mobile (`AppShell.svelte`) |
| Profile | `web/src/routes/profile/+page.svelte` | Auth / None | Personal Hub (including the persisted admin in `AUTH_MODE=none`): identity header (avatar, display name, role badge, linked profile count, and `Settings` link to `/settings`), calendar-gated Timely Personal Highlights card (`/api/v1/stats/highlights/current`, titled "Highlights & Patterns" year-round and overridden by seasonal/holiday titles like "Festive Season", decoupled from Year in Review, with per-window "Show on Live Activity" restore), conditional `PersonalRequestsCard` (`/api/v1/stats/request-funnel/me`, gated on `capabilitiesStore.seerrIntegrationEnabled`, linked media profiles, and `hasAnyRequests`), and tailored empty/onboarding states (including `ManageAccountSheet` launcher for unlinked admins) |
| Settings | `web/src/routes/settings/+page.svelte` | Auth / None | Personal Settings & Preferences with URL-synced `#preferences` / `#account` / `#security` tabs (`SegmentedControl`, `BackLink` to `/profile`; `#security` omitted in `AUTH_MODE=none`): `SettingsPreferencesPanel` (instant-save Appearance & Motion and Display & Analytics cards with live timestamp preview), `SettingsAccountPanel` (avatar dropzone, display name, Media Server Links with `ManageAccountSheet` for admins), and `SettingsSecurityPanel` (local password change / SSO notice + `SignOutConfirmation` with cross-tab unsaved-changes warning) |
| Admin | `web/src/routes/admin/+page.svelte` | `ADMIN` | URL-synced tabbed sections (Servers, API Keys, Guardrails, Webhooks, Integrations [shown only when `capabilitiesStore.seerrIntegrationEnabled`], Tasks, Backups, Import; legacy `#accounts`/`?section=accounts` redirects to `/users`): multi-instance server list (`AddServerModal` for Plex OAuth, Jellyfin Quick Connect & manual token/API-key connect with non-blocking post-connect history import handoff, server limit enforcement, env-managed read-only badges, slug + external URL editing, copyable `/tautulli/{slug}` basePath, disconnect/remove), API keys, guardrails & audit log, `WebhooksPanel`, `WebhookComposerModal`, `WebhookEventPicker`, `webhookCatalog.ts`, `IntegrationsPanel`, `ScheduledTasksPanel`, `BackupsPanel`, Media Server (`ServerHistoryImportPanel`), Tautulli (`TautulliImportPanel`), Tracearr (`TracearrImportPanel`), & Deduplicate (`DuplicateReconciliationPanel`) imports |
| Login | `web/src/routes/login/+page.svelte` | Public | Local login + OIDC SSO redirect button |
| Setup | `web/src/routes/setup/+page.svelte` | Public (first-run) | Initial local admin account creation when `setupRequired` is true |

## Reactive Stores (`web/src/lib/stores/`)

| Store File | Responsibility |
|---|---|
| `web/src/lib/stores/auth.svelte.ts` | Auth provider discovery, current `principal`, login/setup/logout state |
| `web/src/lib/stores/capabilities.svelte.ts` | Authenticated `/api/v1/system/capabilities` optional feature-flag discovery (`seerrIntegration`, `tautulliCompatApi`), fail-closed defaults & logout reset |
| `web/src/lib/stores/streams.svelte.ts` | `EventSource` client for `/api/v1/streams/events` with stall detection, backoff, live `streams` state & `server_status` listener dispatch |
| `web/src/lib/stores/servers.svelte.ts` | Live SSE `server_status` updates (`applyServers`) + 30s visibility-aware `/api/v1/servers` fallback poll; tracks `configuredServers` & `hasMultipleServers` |
| `web/src/lib/stores/preferences.svelte.ts` | Syncs user preferences (`/api/v1/auth/me/preferences`) with `localStorage` cache, optimistic instant-save (`updateImmediate`) for Appearance & Motion, and drives `themeStore` |
| `web/src/lib/stores/theme.svelte.ts` | `system`/`dark`/`light` mode + 8-preset `palette` resolution (`web/src/lib/theme/palettes.ts`, `web/src/lib/styles/palettes.css`) synced to DOM (`data-palette`, `meta[name="theme-color"]`) + inline anti-FOUC script in `web/src/app.html` |
| `web/src/lib/stores/mediaDetails.svelte.ts` | Global modal & removed-media popover controller fetching `/api/v1/media/{ratingKey}` with proactive availability suppression and in-session 404 caching |
| `web/src/lib/stores/terminations.svelte.ts` | `TerminationTracker` tracking accepted stream terminations until stopped or overdue |
| `web/src/lib/stores/clock.svelte.ts` | Shared ref-counted 30s clock driving relative `<Timestamp>` updates without per-component timers |

## Components, Helpers & PWA Shell

| Area | Path | Contents |
|---|---|---|
| Layout | `web/src/lib/components/layout` | `AppShell.svelte` (collapsible sidebar & mobile bottom nav with `/profile` and `/settings` links, server status popover, `MediaDetailsModal`, `MediaUnavailablePopover`), `MiruLogo.svelte` |
| UI primitives | `web/src/lib/components/ui` | `ActionMenu`, `BackLink`, `BackToTop`, `Button`, `Checkbox`, `Confirmation`, `ConfirmDestructiveButton`, `ConfirmDialog`, `ConfirmPopover`, `DatePicker`, `EmptyState`, `HoldToConfirmButton`, `Modal`, `OverlayScrollbar`, `PageHeader`, `RangeTabs`, `SegmentedControl`, `Select`, `Sheet`, `Skeleton`, `StatusBadge`, `Switch`, `Tag`, `Timestamp`, `badgeTones.ts` |
| Domain widgets | `web/src/lib/components/miru` | `AddServerModal`, `ExcludedLibrariesModal`, `LibrarySelectionList`, `LibraryBundleDetail`, `LibraryBundleModal`, `LibraryBundlesPanel`, `LiveSummaryCard`, `StreamCard`, `MusicStreamCard`, `BarChart`, `DailyActivityPanel`, `DailyActivityMobile`, `HistoryAnalyticsSection`, `PlaybackLogFilterBar`, `FilterFacetPill`, `RecentlyWatchedPanel`, `PersonalHighlightsPeek`, `PersonalHighlightsPeekContent`, `HighlightPatternCard`, `TopWatchedPanel`, `ViewingHeatmap`, `ViewingHeatmapDesktop`, `ViewingHeatmapMobile`, `ClientsCodecsPanel`, `TranscodeCausesPanel`, `KpiCard`, `SegmentedBar`, `LibrarySectionDetail`, `StorageRoiQualityTiers`, `RequestFunnelPanel`, `PersonalRequestsCard`, `ZombieRequestsPanel`, `MediaDetailsModal`, `MediaUnavailablePopover`, `PlayRow`, `PlayDetailContent`, `ProxiedImage`, `ServerBadge`, `ServerProviderGlyph`, `ServerFilterBar`, `ServerStatusList`, `ServerStatusPopover`, `TerminateStreamSheet`, `ServerHistoryImportPanel`, `TautulliImportPanel`, `TracearrImportPanel`, `DuplicateReconciliationPanel`, `UserNameEditor`, `PasswordStrengthChecklist`, `CreateAccountSheet`, `CreateUnclaimedProfileSheet`, `ManageAccountSheet`, `LinkMediaUserSheet`, `MediaUserPicker`, `WrappedSection`, `WrappedPatternIcon`, `WebhooksPanel`, `WebhookComposerModal`, `WebhookEventPicker`, `webhookCatalog.ts`, `IntegrationsPanel`, `ScheduledTasksPanel`, `BackupsPanel`, `BackupS3ConfigSheet`, `SettingsPreferencesPanel`, `SettingsAccountPanel`, `SettingsSecurityPanel`, `SignOutConfirmation`, `UnlinkedUserEmptyState` |
| Actions & helpers | `web/src/lib/actions`, `web/src/lib` | `modalDialog.ts`, `searchShortcut.ts`, `sheetDrag.ts`, `smoothResize.ts`, `motion.ts`, `artwork.ts` (canonical artwork width bucketing matching `ArtworkProxyService.CANONICAL_DIMENSION_BUCKETS`, DPR-aware `srcset`, and intrinsic aspect-ratio sizing), `avatarUpload.ts` (client-side `OffscreenCanvas`/`<canvas>` avatar downscaling & WebP re-encoding before upload), `historySearchShorthand.ts` (client-side `key:value` shorthand parser promoting recognized tokens into multi-select Playback History facet pills while preserving literal title searches), `wrappedSeason.ts` (Dec 1 – Jan 7 Year in Review seasonal spotlight window, default year, completed-year check, and year picker options), `wrappedRanking.ts` (Year in Review ranking mode resolution, duplicate-title year disambiguation, canonical viewer/rewatch formatters), `wrappedHighlights.ts` (browser IANA timezone helper, routeCache keys for Wrapped and Timely Personal Highlights, confidence-gated Standout Pick reason formatting, unified Highlights & Patterns deck builder with seasonal theme accents and legacy highlights fallback), `logArrivals.svelte.ts` (reusable event-log arrival & in-place update tracker), `badgePulse.svelte.ts` (short-lived one-shot `StatusBadge` confirmation pulse tracker for explicit admin mutations), `accounts.ts` (account guard helpers, role/link comparisons, username suggestion), `routeCache.ts` (principal-scoped SWR route snapshot, scope token, prefix invalidation, clear listeners & loaded-image cache), `query/createMiruQuery.svelte.ts`, `query/queryRegistry.ts`, `query/queryKeys.ts` (zero-dep Svelte 5 Rune query primitive with frame-0 SWR hydration, ref-counted per-principal in-flight dedupe, `AbortSignal` cancellation, 150ms delayed `refreshing`, cross-route prefix invalidation & optimistic updates), `authRedirect.ts` (safe same-origin redirect validation + `sessionStorage` OIDC return path), `utils.ts` (formatters, `cn`, `streamKey`, `validatePassword`, `buildPaginationItems`), `heatmap.ts` (shared heatmap grouping/intensity/window helpers), `viewport.ts` (reactive breakpoint queries), `tautulliUpload.ts` (browser gzip `CompressionStream` + sequential chunked upload & async job poller), `tracearrImport.ts` (Tracearr Public API v2 inspect, job start, abortable polling & cancel helpers), `serverHistoryImport.ts` (native Plex/Jellyfin/Silo history preflight, deep-sync trigger, job start, abortable polling, cancel & error formatting helpers), `duplicateReconciliation.ts` (post-hoc duplicate reconciliation preview/pairs/apply polling & telemetry label helpers), `staleMediaCsv.ts`, `zombieRequestsCsv.ts`, `requestFunnel.ts`, `storageRoi.ts`, `liveConnection.ts`, `serverLabels.ts` (duplicate server display-name disambiguation), `serverSlug.ts` (client-side server slug validation), `serverStatus.ts`, `jellyfin.ts`, `clipboard.ts`, `scrollLock.ts` |
| PWA & static | `web/src/service-worker.ts`, `web/static` | Offline app-shell caching (explicitly bypasses `/api/`, `/tautulli/`, `/healthz`, `/readyz`), `manifest.webmanifest`, icons |

## Frontend & E2E Tests

- **Unit/component tests:** Vitest (`happy-dom`) colocated as `*.test.ts` beside stores, helpers, components, and routes (`cd web && bun run test`).
- **Playwright E2E (`web/e2e/`, `web/playwright.config.ts`):** Includes `web/e2e/accessibility.spec.ts` (WCAG 2.2 AA). Boots the real `miru-app/build/libs/miru-all.jar` serving `web/build` via `web/e2e/helpers/miru-server.ts` against mock Plex (`mock-plex.ts`), Jellyfin (`mock-jellyfin.ts`), OIDC (`mock-oidc.ts`), and Tautulli SQLite fixtures (`tautulli-fixture.ts`).

## Local Dev Server

When asked to start a local dev server:

1. Rebuild `miru-app/build/libs/miru-all.jar` (`./gradlew shadowJar`) if missing or stale after backend changes.
2. Copy `miru-app/build/libs/miru-all.jar` to `/tmp/miru-dev.jar` (so subsequent Gradle rebuilds cannot overwrite the running JAR and trigger `NoClassDefFoundError`) and start the backend daemon on `http://127.0.0.1:8080` with `AUTH_MODE=none`, a `>= 32`-char dev `MIRU_ENCRYPTION_KEY`, and an isolated SQLite DB so existing databases in `data/` stay untouched:
   `cp miru-app/build/libs/miru-all.jar /tmp/miru-dev.jar && AUTH_MODE=none MIRU_ENCRYPTION_KEY=dev-local-encryption-key-32-chars-min DB_SQLITE_PATH=./data/dev-miru.db java -jar /tmp/miru-dev.jar`
3. Start the Vite HMR dev server daemon on `http://127.0.0.1:5173` (proxies `/api` to `MIRU_API_URL`, default `http://localhost:8080`):
   `cd web && bun run dev -- --host 127.0.0.1 --port 5173`
4. Verify `http://127.0.0.1:8080/healthz` and `http://127.0.0.1:5173/` respond before reporting URLs.

### Bits UI & UI Primitive Contracts

- **Reuse `$components/ui` first:** Prefer existing wrappers in `web/src/lib/components/ui` (`Modal`, `Sheet`, `ConfirmDialog`, `ConfirmPopover`, `Select`, `Switch`, `Checkbox`, `ActionMenu`, `DatePicker`, `RangeTabs`, `SegmentedControl`, `Button`) before importing raw `bits-ui` in routes or `web/src/lib/components/miru`. Miru uses headless `bits-ui` styled per `DESIGN.md`—never assume `shadcn-svelte` CLI components (`Card.*`, `Field.*`, `Badge`) or `components.json`.
- **Verify unfamiliar APIs via `llms.txt`:** Before wiring an unwrapped `bits-ui` primitive or checking its `data-*` state attributes, fetch `https://bits-ui.com/docs/components/<kebab-name>/llms.txt` (root index at `https://bits-ui.com/llms.txt`).
- **Svelte 5 delegation & refs only:** Never use legacy `asChild`, `let:` slot props, or `el`. Use `{#snippet child({ props })}` with `{...props}` for render delegation, `bind:ref` for DOM nodes, and `bits-ui` prop helpers (`WithoutChild`, `WithoutChildrenOrChild`, `WithElementRef`) when typing wrapper `$props()`.
- **Explicit portals & WCAG 2.2 AA overlays:** Overlay primitives (`Dialog`, `AlertDialog`, `Popover`, `Select`, `Combobox`, `DropdownMenu`) do not auto-portal—always wrap `*.Content` in `<*.Portal>`. Include accessible titles/descriptions (`*.Title` / `*.Description`, `sr-only` when visually hidden) so `web/e2e/accessibility.spec.ts` stays green, and wrap tooltips in `<Tooltip.Provider>`.
- **Selection discriminants:** Always pass explicit `type="single"` or `type="multiple"` with `bind:value` (`string` or `string[]`) on `Select.Root`, `Combobox.Root`, `Accordion.Root`, and `ToggleGroup.Root`—never `multiple` booleans or `{ value, label }` selected objects. Render trigger labels from state (`Select.Value` does not exist).
- **Transitions & Floating UI:** Never pass `transition` / `inTransition` / `outTransition` props to `bits-ui`. Pair `forceMount` with `{#snippet child({ props, open })}` + `{#if open}` and respect `motion.ts`; for Floating UI content (`Popover.Content`, `DropdownMenu.Content`, `Select.Content`, `Combobox.Content`, `Tooltip.Content`), destructure `{ wrapperProps, props, open }` and place `<div {...wrapperProps}>` outside the transitioned `<div {...props}>` element so positioning transforms do not collide.