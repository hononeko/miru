# Frontend Guidelines (`web/AGENTS.md`)

Miru's web client is a SvelteKit 5 SPA (`ssr = false`, `prerender = false`) built with Bun, Tailwind CSS, and headless `bits-ui`. Read `../.context/domains/frontend-web.md` before searching `web/` for route, store, helper, and component paths, follow `../DESIGN.md` and `../PRODUCT.md` for visual tokens, typography, and layout contracts, and follow `UI_GUIDELINES.md` for Impeccable-vetted CSS, typography, scroll-affordance, and microinteraction practices.

## 1. Tooling & API Client

* **Bun only:** Always use `bun` and `bunx` inside `web/`—never `npm`, `npx`, `pnpm`, or `yarn`.
* **Path aliases:** Use `$lib` (`src/lib`), `$components` (`src/lib/components`), `$api` (`src/lib/api`), `$stores` (`src/lib/stores`), and `$testing` (`src/testing`).
* **Generated OpenAPI types:** Consume endpoints through `$api/client` (`api`, `unwrap()`, `MiruApiError`) and `$api/types`. Never hand-edit `src/lib/api/schema.d.ts`—regenerate from `../miru-api/src/main/resources/openapi/openapi.yaml` with `bun run api:gen` (enforced by `bun run api:check`).
* **Generated palette tokens:** Edit `src/lib/theme/paletteTokens.ts` and regenerate `src/lib/styles/palettes.css`, `src/lib/theme/paletteCatalog.generated.ts`, and the anti-FOUC map in `src/app.html` with `bun run palettes:gen` (verify with `bun run palettes:check`).

## 2. Svelte 5 Runes & Data Fetching

* **Runes only:** Use Svelte 5 Runes (`$state`, `$derived`, `$derived.by`, `$props`) and `.svelte.ts` modules. Do not introduce legacy `svelte/store` (`writable`/`readable`), `export let`, `$:`, `on:` directives, or `createEventDispatcher`.
* **Query & cache primitives:** Use `createMiruQuery` / `createMiruPaginatedQuery` (`$lib/query/`) and `$lib/routeCache.ts` for API reads, SWR hydration, `AbortSignal` cancellation, and prefix invalidation—never write ad-hoc `fetch` + state-mutation loops inside `$effect`.
* **Motion & timers:** Gate animations with `$lib/motion.ts` (respecting user motion preferences) and subscribe to `$stores/clock.svelte.ts` instead of creating per-component `setInterval` timers for relative timestamps.

## 3. Headless Bits UI & `$components/ui` Contracts

* **Reuse `$components/ui` exclusively:** All `bits-ui` primitives are wrapped in `src/lib/components/ui/` (`Modal`, `Sheet`, `DialogShell`, `DropdownMenu`, `MultiSelect`, `Popover`, `ConfirmDialog`, `ConfirmPopover`, `Select`, `Switch`, `Checkbox`, `ActionMenu`, `DatePicker`, `RangeTabs`, `SegmentedControl`, `Button`, `MiddleTruncate`); direct `bits-ui` imports outside `src/lib/components/ui/` are forbidden and guarded by `bitsUiContainment.test.ts`. Miru does not use `shadcn-svelte` (`components.json`, `Card.*`, `Field.*`, `Badge`).
* **Verify unfamiliar APIs via `llms.txt`:** Before wiring an unwrapped `bits-ui` primitive or checking its `data-*` state attributes, fetch `https://bits-ui.com/docs/components/<kebab-name>/llms.txt` (root index at `https://bits-ui.com/llms.txt`).
* **Svelte 5 delegation & refs:** Never use legacy `asChild`, `let:` slot props, or `el`. Use `{#snippet child({ props })}` with `{...props}` for render delegation, `bind:ref` for DOM element references, and `bits-ui` type helpers (`WithoutChild`, `WithoutChildrenOrChild`, `WithElementRef`) on wrapper `$props()`.
* **Explicit portals & WCAG 2.2 AA overlays:** `Dialog`, `AlertDialog`, `Popover`, `Select`, `Combobox`, and `DropdownMenu` do not auto-portal—always wrap `*.Content` in `<*.Portal>`. Provide `*.Title` and `*.Description` (`sr-only` when visually hidden) so `e2e/accessibility.spec.ts` stays green, and wrap tooltips in `<Tooltip.Provider>`.
* **Selection discriminants:** Always pass explicit `type="single"` or `type="multiple"` with `bind:value` (`string` or `string[]`) on `Select.Root`, `Combobox.Root`, `Accordion.Root`, and `ToggleGroup.Root`—never `multiple` booleans or `{ value, label }` selected objects. Render trigger labels from state (`Select.Value` does not exist).
* **Transitions & Floating UI:** Never pass `transition` / `inTransition` / `outTransition` props to `bits-ui`. Pair `forceMount` with `{#snippet child({ props, open })}` + `{#if open}` gated by `$lib/motion.ts`; on Floating UI content (`Popover.Content`, `DropdownMenu.Content`, `Select.Content`, `Combobox.Content`, `Tooltip.Content`), destructure `{ wrapperProps, props, open }` and keep `<div {...wrapperProps}>` outside the transitioned `<div {...props}>` element so positioning transforms do not collide.

## 4. Verification

Colocate Vitest (`happy-dom`) unit/component tests as `*.test.ts` beside stores, helpers, components, and routes. Run `bun run check && bun run test` while iterating, and `bun run api:check && bun run palettes:check && bun run build` (plus Playwright E2E when changing UI flows or accessibility) before finishing.
