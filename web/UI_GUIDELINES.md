# Web UI & CSS Craft Guidelines (`web/UI_GUIDELINES.md`)

Practical CSS, typography, layout, and microinteraction guidelines for Miru (`web/`), distilled from modern pure-CSS UI patterns and vetted against **Impeccable** (Operate mode, `craft-floor`, `animate`, `typeset`, `layout`) and Miru's design contracts (`../DESIGN.md`, `../PRODUCT.md`).

> **Scope rule:** Miru is an **Operate** surface (always-on desktop dashboard + 10-second phone telemetry glance). Patterns that belong to **Persuade** or **Experience** surfaces (marketing heroes, showcases) are explicitly gated or excluded below.

---

## 1. Surface Restraint & Visual Hierarchy

- **Proximity before boxes:** Group related metadata with spacing and alignment before adding another container. Never nest bordered cards inside bordered cards; use hairline dividers or flat tonal raised rows (`bg-elevated`) inside a bordered `bg-surface` section (`DESIGN.md`: *The Flat-at-Rest Rule*).
- **Borderless media grids:** On poster/cover grids inside an already-framed section (e.g., `LibrariesRecentGrid`), let artwork and typography sit directly on the surface without per-item card borders or background fills. Keep 1px hairline borders on top-level telemetry cards (`StreamCard`, `LiveSummaryCard`, `KpiCard`) where scanning density needs crisp boundaries.
- **Compact left-aligned identity headers:** Pair compact avatars (`24–40px`) beside left-aligned names and metadata instead of centered banners. This preserves a clean left scan edge and minimizes vertical waste.
- **Metric proximity via vertical stacks:** Present summary metrics as compact horizontal groups of vertically stacked label-above-value pairs (small muted label above bold tabular `JetBrains Mono` figure) instead of stretched left-label / right-value rows separated by empty whitespace.
- **Exact numeric readouts over vague visual scales:** Prefer a single semantic icon paired with an exact tabular value (e.g., `24.8 Mbps`, `4.85`, `1.4x`) over ambiguous multi-icon strips (like 5-star meters) so values compare cleanly across cards.
- **Strict button hierarchy:** Never place two solid filled buttons side-by-side as equals. Keep at most one primary (`variant="primary"`) per view or action group, paired with lower-emphasis `secondary`, `outline`, or `ghost` siblings.
- **Layered elevation only when earned:** Keep resting surfaces flat (`DESIGN.md`). Reserve real shadows for floating overlays (`shadow-xl` + strong border), interactive hover lift (`primary` lift), and live playing streams (*The Glow Means Live Rule*). When authoring shadows for elevated surfaces, pair a tight contact shadow with a soft offset ambient shadow rather than a zero-offset colored halo.
- **Concentric corners:** Match nested radii to outer padding (`inner radius ≈ outer radius − padding`): `rounded-2xl` (`16px`) + `p-3` (`12px`) around `rounded-md`/`rounded-sm` (`4–6px`) posters and inset blocks; `rounded-xl` (`12px`) + `p-2` (`8px`) around inset rows.

---

## 2. Typography & Optical Polish

- **Fixed `rem` scale for Operate UI (not fluid `clamp()`):** Keep predictable, fixed `rem` type roles (`DESIGN.md` type ramp, `12px` UI floor) in dashboards, tables, and settings. Reserve fluid `clamp()` sizing strictly for Persuade/Experience display headlines, and always include a `rem` component in the preferred expression (e.g. `clamp(1.5rem, 1rem + 3vw, 3.5rem)`) so 200% browser text zoom (WCAG 1.4.4) still scales.
- **Reserve bold width on weight-toggling tabs:** Never let an active tab or segment shift sibling widths when toggling `font-medium` -> `font-semibold`. Use `.miru-reserve-bold` (`display: inline-grid` with a `::after` ghost carrying `content: attr(data-text) / ''`, `font-weight: 600`, `visibility: hidden`, `height: 0; overflow: hidden`) so horizontal width stays locked without duplicating DOM `textContent` or screen-reader announcements.
- **Balanced headings & orphan-free body copy:** Apply `text-balance` (`text-wrap: balance`) on headings, modal titles, and empty-state titles, and `text-pretty` (`text-wrap: pretty`) on multi-line descriptions, synopses, and alert copy. Avoid blanket `hyphens: auto` on UI copy—technical identifiers, server names, and usernames hyphenate poorly; keep `<html lang="en">` and scope `hyphens: auto` only to narrow long-form prose if ever needed.
- **Descender-clearing underlines:** Set proportional `text-underline-offset: 0.18em` across `:where(a, button)` in `src/app.css` so both `<a>` links and link-styled `<button>` titles clear descenders cleanly.
- **Middle truncation for filenames:** Truncate long filenames (backup archives, uploaded SQLite databases, exports) in the middle using `<MiddleTruncate>` (`src/lib/components/ui/MiddleTruncate.svelte` + `splitFilenameForMiddleTruncate`), preserving compound extensions (`.db.gz.enc`, `.db.gz`, `.sqlite3`, `.csv`) with `flex-shrink: 0` while pairing a single `sr-only select-none` text node with `aria-hidden="true"` visual spans so screen readers announce one unbroken filename and copy-paste never duplicates it.
- **Line-clamped headings with recovery:** Always pair `line-clamp-*` on multi-column cards with `break-words` / `wrap-anywhere` and either a `title` tooltip or clickable detail modal so truncated metadata is never lost.
- **Typographic punctuation in prose only:** Use curly quotes (`“ ”` / `‘ ’`) and real ellipses (`…`) in user-facing UI copy, never inside code snippets, CLI commands, inputs, or search-shorthand examples (`player:"Apple TV"`).
- **Optical cap-height trim (`text-box: trim-both cap alphabetic`) — use with care:** Only apply `text-box` to a dedicated block/inline label child (never directly on an `inline-flex` button/badge, where anonymous flex items are not trimmed), verify mixed-case x-height optical centering across all shipped sizes, and treat it as a progressive enhancement whose untrimmed layout is already balanced.
- **Small-caps acronyms & superscripts:** Reserve `font-variant-caps: all-small-caps` for long-form Read prose using fonts with real OpenType small caps—never shrink uppercase telemetry tokens (`HEVC`, `LAN`, `WAN`, `4K`, `OIDC`, `SSE`). Tailwind Preflight already resets `sup`/`sub` (`line-height: 0; position: relative; vertical-align: baseline`) to protect line rhythm.

---

## 3. Scroll & Overflow Affordances

- **Scroll-driven edge fades (`mask-image` + `scroll(self inline)`):** For horizontally scrollable chip/tab strips without chevron controls (e.g., `AdminImportRouterPanel` sub-tabs, `WebhookEventPicker` mobile categories), apply `.miru-scroll-fade-x` from `src/app.css`. It pairs `@property`-typed `--miru-fade-l` / `--miru-fade-r` lengths with `mask-image` and `@supports (animation-timeline: scroll(self inline))` so:
  - Fades work over **any** background surface (`canvas`, `surface`, `elevated`, tinted rows) without hardcoding gradient stop colors.
  - Non-overflowing strips keep an inactive timeline (`0px` fade), and browsers without scroll-driven animations degrade cleanly to `0px` with zero clipping.
  - When a strip also needs clickable `<` / `>` scroll buttons (`SegmentedControl`), match the gradient fade color to the control's `surface` prop (`from-surface` vs `from-canvas`).
- **Compositor-only scroll-linked headers:** Never animate `height` or `font-size` on a sticky header (`scroll-timeline` collapsing banners cause layout thrashing and sticky-scroll oscillation). Keep headers compact and use compositor-only cues (`opacity`, `border-color`, `background-color`, or compact sticky title reveal as in `MediaDetailsModal`).
- **Native overscroll physics:** Use `overscroll-contain` on scroll-trapped modals, drawers, and sidebars to prevent scroll chaining to the page. Never fake elastic rubber-band overscroll in JS on web lists.

---

## 4. Tactile Controls & Real-Time Feedback

- **Switches with press feedback & contrast (`Switch`):** Maintain `>= 3:1` non-text contrast (WCAG 1.4.11) in both unchecked and checked states across all 8 palettes, preserve `>= 44×44px` mobile hit areas via pseudo-element hit expansion, animate the thumb with Miru's trailing-edge squeeze plus subtle `:active` press elongation (disabled under `motion-reduce` and `:disabled`), and never rely on raw `:has(:checked)` pseudo-elements in place of semantic `role="switch"` controls.
- **Animated SVG checkmarks (`Checkbox`):** Draw check and indeterminate marks smoothly with `stroke-dasharray` / `stroke-dashoffset` within `150–180ms` (`--ease-out-quart`), paired with subtle `:active` press scale (`0.92`), high-contrast forced-colors support, and `motion-reduce` instant transitions.
- **Static labels over floating labels:** Keep static top-aligned Montserrat `12px` labels above fields (`DESIGN.md`). Avoid Material-style labels that float inside inputs—they conflict with placeholder examples, break `<select>`/`<input type="date">` and browser autofill consistency, and risk dropping below the `12px` floor. Use `:focus-within` on composite field wrappers (icon + input + action buttons) when styling multi-part field containers without JS.
- **Unified real-time password validation (`PasswordStrengthChecklist`):** Always reuse `src/lib/components/miru/PasswordStrengthChecklist.svelte` across password creation, setup, reset, and change forms so requirements update live as the user types with distinct met/unmet icons (`CircleCheck` vs `Circle`), `sr-only` status prefixes (WCAG 1.4.1), and crisp arrival transitions (`animate-icon-pop`).
- **Accessible hold-to-confirm (`HoldToConfirmButton`):** Reserve hold-to-confirm (`1.1s` fill, cancels on early release) for high-consequence destructive actions, and always pair it with a top-edge WCAG 1.4.11 progress rail (visible above a mobile thumb) plus an accessible two-click / keyboard arming fallback (WCAG 2.5.1).

---

## 5. Purposeful Motion & Continuity

- **Operate timing budget:** Keep immediate control feedback at `100–150ms`, routine state changes at `150–250ms`, and deliberate layout/overlay/view transitions at `220–360ms` (`--ease-out-quart`). Exits should be faster than entrances; never block task completion with page-load choreography.
- **Theme switch radial reveal (`runThemeTransition`):** Anchor light/dark theme toggles to the exact control clicked (or focused via keyboard) using the View Transitions API (`document.startViewTransition`) with a circular `clip-path` reveal expanding from the toggle center over `360ms` (`cubic-bezier(0.22, 1, 0.36, 1)`). Always skip immediately when `prefersReducedMotion()` is active (OS or Miru `data-motion="reduced"`), when `startViewTransition` is unsupported, or when the resolved theme does not change.
- **Connected multi-step progress:** In stepped wizards (`WebhookComposerHeader`, `AddServerModal`), connect step nodes with a 2px hairline track whose inner fill transitions via `transform: scaleX(0 -> 1)` (`220ms --ease-out-quart`) as steps complete so progression reads continuously.
- **Smooth loading & empty-state transitions:** Prefer geometry-matched `<Skeleton>` placeholders over centered spinners, crossfade images over placeholders (`ProxiedImage`), and overlap list-to-empty-state transitions in a shared grid cell (`col-start-1 row-start-1` with `streamCardIn` / `streamCardOut`, as in `+page.svelte` and `users/+page.svelte`) so clearing the last item settles calmly without abrupt snapping.
- **Progressive CSS Anchor Positioning:** If authoring hover-following pills in future surfaces, gate strictly behind `@supports (anchor-name: --x)`, keep standard `:hover` styling as the fallback, fade opacity cleanly on pointer leave so the pill never snaps to `(0, 0)`, and disable glide transitions under `motion-reduce`. For active selection indicators, prefer Miru's cross-browser `SegmentedControl` indicator.
- **Reduced motion everywhere:** Honor both OS `prefers-reduced-motion: reduce` and Miru's in-app `:root[data-motion='reduced']` override (`motion-reduce:` Tailwind variant + `$lib/motion.ts` `prefersReducedMotion()`). Reduced motion replaces spatial travel with calm opacity/color state cues—it never hides meaningful feedback.

---

## 6. Explicit Non-Goals for Miru (Operate Anti-Patterns)

Do **not** adopt these patterns from general CSS trick collections on Miru's Operate surfaces:

| Pattern | Why excluded in Miru |
|---|---|
| **Dynamic `blur(40px)` glow behind every poster/album card** | Violates *The Glow Means Live Rule* and *The Flat-at-Rest Rule*, creates heavy paint cost across multi-card grids, and threatens WCAG contrast. Use bounded, scrim-guarded backdrops only in hero dialogs (`MediaDetailsHero`). |
| **Cursor-following border glow across card grids** | Violates *The Glow Means Live Rule*, adds decorative noise to an always-on dashboard, does not work on phones, triggers root style recalculations when bound to `:root`, and causes mobile repaint issues with `background-attachment: fixed`. |
| **Pure CSS confetti (`random()` + empty `<i>` nodes)** | Experimental non-standard `random()`, unsemantic empty DOM elements, and decorative celebration noise misaligned with Miru's calm technical voice. |
| **SVG `<feTurbulence>` noise grain overlays** | Miru uses flat solid tonal surfaces (no large atmospheric gradients prone to 8-bit banding), and full-bleed SVG filter tiles waste paint time while risking muddied text contrast. |
| **Floating-inside-input labels** | Breaks placeholder examples, `<select>`/date inputs, autofill reliability, and the `12px` floor; slower to scan than static top-aligned labels. |
| **JS-simulated elastic overscroll & swipe-only destructive rows** | Fights native OS scroll physics and risks accidental destructive triggers or inaccessible pointer-only flows (WCAG 2.5.1). |
