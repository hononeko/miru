---
name: Miru
description: A calm, precise, warm monitor for self-hosted media servers, in the Hononeko family's tabby orange on spruce green.
colors:
  tabby-orange: "#e07a2c"
  tabby-orange-dusk: "#f08a3c"
  tabby-ink: "#a84b18"
  tabby-ink-dusk: "#f4a259"
  tabby-wash: "#fdf0e3"
  tabby-wash-dusk: "#311602"
  pine-green: "#1f4d3a"
  pine-mist: "#5c7a68"
  pine-ink: "#12301f"
  pine-ink-dusk: "#b7cfc0"
  pine-wash: "#e6efe9"
  pine-wash-dusk: "#15261c"
  cool-stone: "#f5f7f5"
  forest-floor: "#030705"
  paper-white: "#ffffff"
  deep-spruce: "#08130d"
  stone-raised: "#e9eee9"
  spruce-raised: "#112019"
  ink-spruce: "#16302a"
  lichen: "#e7ebe4"
  moss-grey: "#4d6359"
  moss-grey-dusk: "#a9bbaf"
  stone-line: "#d6dcd6"
  spruce-line: "#24382d"
  field-edge: "#7b8a82"
  field-edge-dusk: "#536a5d"
  direct-play: "#047857"
  direct-stream: "#0369a1"
  hw-transcode: "#6b35b5"
  sw-transcode: "#9e1071"
  success: "#166534"
  success-dusk: "#4ade80"
  success-wash: "#f0fdf4"
  success-wash-dusk: "#0c2617"
  warning-amber: "#694e00"
  danger-rose: "#d4174a"
  danger-wash: "#fff1f2"
  danger-wash-dusk: "#331115"
typography:
  wordmark:
    fontFamily: "Josefin Sans, ui-sans-serif, system-ui, sans-serif"
    fontSize: "1.875rem"
    fontWeight: 700
    lineHeight: 1.2
    letterSpacing: "0.025em"
  headline:
    fontFamily: "Montserrat, ui-sans-serif, system-ui, sans-serif"
    fontSize: "1rem"
    fontWeight: 600
    lineHeight: 1.5
  title:
    fontFamily: "Montserrat, ui-sans-serif, system-ui, sans-serif"
    fontSize: "0.875rem"
    fontWeight: 600
    lineHeight: 1.43
  body:
    fontFamily: "Inter, ui-sans-serif, system-ui, sans-serif"
    fontSize: "0.875rem"
    fontWeight: 400
    lineHeight: 1.43
  label:
    fontFamily: "Montserrat, ui-sans-serif, system-ui, sans-serif"
    fontSize: "0.75rem"
    fontWeight: 600
    lineHeight: 1.33
  reading:
    fontFamily: "JetBrains Mono, ui-monospace, SFMono-Regular, monospace"
    fontSize: "1.5rem"
    fontWeight: 700
    lineHeight: 1.33
    letterSpacing: "-0.025em"
    fontFeature: "tnum"
  data:
    fontFamily: "JetBrains Mono, ui-monospace, SFMono-Regular, monospace"
    fontSize: "0.75rem"
    fontWeight: 500
    lineHeight: 1.33
    fontFeature: "tnum"
rounded:
  segment: "6px"
  control: "8px"
  card: "12px"
  media-card: "16px"
  sheet: "16px"
  pill: "9999px"
spacing:
  hairline: "2px"
  tight: "6px"
  group: "12px"
  card: "16px"
  section: "20px"
  gutter-phone: "16px"
  gutter-tablet: "24px"
  gutter-desktop: "32px"
components:
  button-primary:
    backgroundColor: "{colors.tabby-orange}"
    textColor: "{colors.ink-spruce}"
    typography: "{typography.label}"
    rounded: "{rounded.control}"
    padding: "0 14px"
    height: "36px"
  button-pine:
    backgroundColor: "{colors.pine-green}"
    textColor: "{colors.paper-white}"
    typography: "{typography.label}"
    rounded: "{rounded.control}"
    padding: "0 14px"
    height: "36px"
  button-secondary:
    backgroundColor: "{colors.stone-raised}"
    textColor: "{colors.ink-spruce}"
    rounded: "{rounded.control}"
    height: "36px"
  button-outline:
    backgroundColor: "transparent"
    textColor: "{colors.ink-spruce}"
    rounded: "{rounded.control}"
    height: "36px"
  button-ghost:
    backgroundColor: "transparent"
    textColor: "{colors.moss-grey}"
    rounded: "{rounded.control}"
    height: "36px"
  button-destructive:
    backgroundColor: "{colors.danger-wash}"
    textColor: "{colors.danger-rose}"
    rounded: "{rounded.control}"
    height: "36px"
  button-destructive-hover:
    backgroundColor: "{colors.danger-rose}"
    textColor: "{colors.paper-white}"
  card:
    backgroundColor: "{colors.paper-white}"
    rounded: "{rounded.card}"
    padding: "16px"
  input:
    backgroundColor: "{colors.cool-stone}"
    textColor: "{colors.ink-spruce}"
    typography: "{typography.body}"
    rounded: "{rounded.control}"
    padding: "8px 12px"
  segment-active:
    backgroundColor: "{colors.pine-wash}"
    textColor: "{colors.pine-ink}"
    typography: "{typography.data}"
    rounded: "{rounded.segment}"
    padding: "4px 10px"
  status-badge:
    backgroundColor: "{colors.stone-raised}"
    textColor: "{colors.moss-grey}"
    typography: "{typography.label}"
    rounded: "{rounded.pill}"
    padding: "4px 10px"
  tag:
    backgroundColor: "{colors.stone-raised}"
    textColor: "{colors.moss-grey}"
    typography: "{typography.label}"
    rounded: "{rounded.segment}"
    padding: "4px 8px"
  nav-item-active:
    backgroundColor: "{colors.tabby-wash}"
    textColor: "{colors.ink-spruce}"
    typography: "{typography.title}"
    rounded: "{rounded.control}"
    padding: "8px 12px"
---

# Design System: Miru

## Overview

**Creative North Star: "The Watchful Tabby"**

Miru (見る, "to watch") is the tabby on the windowsill: calm, curious, and alert only when something moves. At rest the interface is quiet spruce and stone, so a screen left open on a desk for hours does not pull at the eye. When something happens (a stream starts, a transcode kicks in, a connection stalls), it says so clearly and warmly, in the tabby orange of the Hononeko family. The calm is earned by precision: exact numbers, plain units, and a state that is never shown as more current than it is.

The mood is **calm, precise and warm**. Density follows the task: Live is glanceable from a phone in ten seconds, History and Admin are dense working surfaces. Warmth comes from the brand (the tabby, the spruce, the painted logo), never from decoration added for its own sake. Components are **tactile and confident**: buttons lift and press, the primary action catches a warm sheen, and a live stream glows. Every one of those effects means something, and each turns off under reduced motion.

Miru is a member of the Hononeko family (hononeko.app, sshx, doppel, koshin). Its palette, fonts and logo follow the family theme, and new work extends that identity rather than replacing it.

**Key Characteristics:**
- Tabby orange on spruce green, over cool stone (light) or forest-floor black (dark); both themes are first-class.
- Tonal layering for depth: canvas, card, raised and sunken surfaces, with shadows only for overlays and lift.
- Four typefaces with fixed jobs: Josefin Sans for the wordmark and page titles, Montserrat for headings and controls, Inter for reading, JetBrains Mono for numbers.
- A semantic status palette for how each stream is delivered, always paired with its name.
- Motion that signals state: lift on hover, a sheen on the primary action, a glow on what is live; all of it disabled under reduced motion.

## Colors

A two-colour brand (tabby orange and pine green) set on neutral stone or spruce, with a separate palette reserved for stream status.

In code the secondary accent family is named `--accent` (`--accent-hi`, `--accent-soft`, `--accent-fg`; Tailwind `*-accent*`), and in the default Hononeko palette it maps to pine green.

### Primary
- **Tabby Orange** (`tabby-orange`, `tabby-orange-dusk` in dark): the brand accent and the colour of "act here". Primary buttons, the live-stream glow and the progress of a playing stream. Fills only; text in this hue uses Tabby Ink.
- **Tabby Ink** (`tabby-ink`, `tabby-ink-dusk` in dark): orange text and icons that pass 4.5:1 (`5.1:1` on `tabby-wash`, `8.2:1` on `tabby-wash-dusk`), such as the active nav icon, orange badges and highlighted values.
- **Tabby Wash** (`tabby-wash`, `tabby-wash-dusk` in dark): the soft orange background behind active navigation and orange badges.

### Secondary
- **Pine Green** (`pine-green`; `pine-mist` in dark): the quieter brand colour for fills, focus rings (`--focus-ring`), borders and light-theme toggles. In dark it lightens to Pine Mist (`4.0:1` on spruce cards, `4.7:1` behind white Pine button text), and toggle switches step lighter again (`--switch-on`, dark knob) so "on" reads at a glance.
- **Pine Ink** (`pine-ink`, `pine-ink-dusk` in dark; `--accent-hi` in code): pine text and icons (links, active segments, highlighted metrics) that pass 4.5:1 in both themes (`12.2:1` on `pine-wash`, `9.6:1` on `pine-wash-dusk`).
- **Pine Wash** (`pine-wash`, `pine-wash-dusk` in dark): the background of active segments and pine badges.

### Status (semantic, never decorative)
- **Direct Play** (`direct-play`), **Direct Stream** (`direct-stream`), **HW Transcode** (`hw-transcode`), **SW Transcode** (`sw-transcode`): how a stream is delivered. Each has a soft background variant and a lighter dark-theme value in `app.css`.
- **Success** (`success`, `success-dusk` in dark) and **Success Wash** (`success-wash`, `success-wash-dusk` in dark): operational health, connectivity, and confirmation states (`Connected`, `Enabled`, `Delivered`, `Active`, `Live`, save notices, checkmarks) — separate from `direct-play`.
- **Warning Amber** (`warning-amber`) and **Danger Rose** (`danger-rose`): reconnecting, stale or failing states; destructive actions. **Danger Wash** (`danger-wash`, `danger-wash-dusk` in dark) backs soft destructive controls and degraded server pills; in dark theme solid destructive hover fills use dark ink (`#1a0508`) over bright rose (`5.35:1`).

### Data
- **Chart series** (`--chart-1`…`--chart-4`): tabby, steel, heather, plum, in that fixed order. They identify series only, never status, and every pair is distinguishable for colour-blind viewers.
- **Heat ramp** (`--heat-1`…`--heat-4`): the viewing heatmap, fewest to most plays. Every step is at least 3:1 against an empty cell in both themes, so one play never looks like none.

### Neutral
- **Cool Stone** / **Forest Floor** (`cool-stone`, `forest-floor`): the page canvas in light and dark.
- **Paper White** / **Deep Spruce** (`paper-white`, `deep-spruce`): cards and sections.
- **Stone Raised** / **Spruce Raised** (`stone-raised`, `spruce-raised`): rows inside cards, secondary buttons, neutral badges.
- **Ink Spruce** / **Lichen** (`ink-spruce`, `lichen`): primary text.
- **Moss Grey** (`moss-grey`, `moss-grey-dusk` in dark): secondary text (`6:1+` on cards and canvas and `5.5:1` on raised rows in light; `8.3:1+` across dark surfaces). Muted text (`--subtle-fg`, `5.0:1+`) is a step lighter, for hints and inactive navigation.
- **Stone Line** / **Spruce Line** (`stone-line`, `spruce-line`): borders and dividers.
- **Field Edge** (`field-edge`, `field-edge-dusk` in dark): the border of inputs and other form controls, at least 3:1 against cards and the page.

### Named Rules
**The Status Is Sacred Rule.** The four stream-decision colours mean only how a stream is delivered, and they never appear without the decision's name. Use the separate `success` semantic token (`--success` / `--success-soft`) for operational health, connectivity, and confirmation states (`Connected`, `Enabled`, `Delivered`, `Active`, `Live`, save notices, checkmarks), and never reuse `direct-play` outside stream delivery.

**The Glow Means Live Rule.** The orange glow and breathing border belong to a stream that is playing *and* whose data is current. A paused stream, or any card while live updates have stopped, loses the glow.

**The Ink, Not Fill, Rule.** Orange and pine as text always use their ink values (Tabby Ink / Tabby Ink Dusk, Pine Ink / Pine Ink Dusk), never the fill values (`tabby-orange`, `pine-mist`), so text keeps 4.5:1 in both themes.

## Typography

**Wordmark and page titles:** Josefin Sans (bold, slightly tracked)
**Headings and controls:** Montserrat (semibold)
**Body:** Inter (regular and medium)
**Numbers and codes:** JetBrains Mono (tabular figures)

**Character:** Josefin Sans carries the family's name, Montserrat gives controls a sturdy geometric voice, Inter keeps reading easy at small sizes, and JetBrains Mono lines numbers up in columns so readings can be compared at a glance.

### Hierarchy
- **Wordmark** (700, 1.875rem on wider screens and 1.5rem on phones, tracked 0.025em): the Miru name and each page's `<h1>`.
- **Headline** (Montserrat 600, 1rem): section headings such as "Active Streams".
- **Title** (Montserrat 600, 0.875rem): card and panel titles.
- **Body** (Inter 400, 0.875rem; 0.75rem for supporting copy): descriptions, table cells, help text. Keep prose within about 70 characters.
- **Label** (Montserrat 600, 0.75rem): form labels, buttons, tab labels, badges.
- **Reading** (JetBrains Mono 700, 1.5rem, tabular): the big number on a stat tile.
- **Data** (JetBrains Mono 500, 0.75rem, tabular): bitrates, durations, timestamps, codec chains, session IDs.

### Named Rules
**The Twelve-Pixel Floor Rule.** No interface text below 12px (`0.75rem`); chart tick labels are the only exception, at 11px (`--text-chart-tick`).

**The Mono Is for Numbers Rule.** JetBrains Mono sets numbers, units, durations and codes. Labels, badges and navigation use Montserrat or Inter, in sentence case or title case, with uppercase reserved for short status words.

## Layout

The app shell changes with width:
- **Phone (under 768px):** a sticky header with the logo, live status and multi-server status popover; content; and a bottom tab bar (with a `Manage` sheet for admins and `Profile` linking directly to `/profile`, which also houses mobile Year in Review access).
- **Tablet (768–1023px):** a 68px compact icon rail on the left that expands on demand as a 240px left-anchored overlay drawer over `<main>` (`Ctrl+B` / `Cmd+B` or the header toggle), keeping page width intact and dismissing cleanly via collapse toggle, backdrop click, `Escape`, route change, or viewport resize without modifying the desktop preference.
- **Desktop (1024px and up):** a unified 240px sidebar with navigation, media server status and the user card that collapses smoothly in-place to the 68px icon rail (`Ctrl+B` / `Cmd+B` or the header toggle, persisted in `localStorage` under `miru-sidebar-collapsed`).

Content sits in a `<main>` capped at 1440px, with 16px, 24px and 32px gutters on phone, tablet and desktop. Sections stack with a 20px gap; cards in a grid sit 12–16px apart.

- **Live vs. historical metrics:** Live Activity leads with a unified `LiveSummaryCard` above the active stream cards (left-aligned **Streams** and **Bandwidth** with a proportional LAN/WAN split bar, plus an integrated **Stream Delivery** footer whenever streams are active); historical metrics (`Direct Play` + `Watch Time`) sit below a hairline divider inside `Activity Overview` alongside its `7d / 30d / 90d` range control. Standard stat tiles (`KpiCard`) on detail pages lay out 2 per row, 4 from 1024px.
- **Stream cards:** 1 column, 2 from 1280px.
- **Analytics panels:** 1 column on phones, 2:1 (`DailyActivityPanel` + `Top Watched`) from 1024px, and a 2×2 grid (`ClientsCodecsPanel`) from 768px so player and transcode labels never truncate. On phones (`< 768px`), `ClientsCodecsPanel` collapses into one tabbed card (`Players | Platforms | Codecs | Reasons`) and `ServerFilterBar` stays on a single horizontally scrollable row with a right-edge fade.
- **Container queries:** a component that lives inside a grid lays itself out by its own width, not the window's. The stream card puts its badges beside the title once its text column is at least 24rem (`@sm`) wide.
- **Adaptive wide data:** dense charts switch representations instead of shrinking targets or hiding data off-screen. Below 768px, `DailyActivityMobile` pages through 7-day windows starting on the latest week with an inline selected-day tray. Below 1024px, `ViewingHeatmapMobile` groups each day into six 4-hour blocks (`00`…`20`) with a bottom sheet for the four exact UTC hours, paginating 30d by 7-day weeks. Wide data tables scroll sideways on phones.

## Elevation & Depth

Depth is mostly tonal: canvas, card, raised row and sunken track each step lighter or darker. Cards carry a hairline shadow in light theme and none in dark, where tone alone separates them. Real shadows mark things that float above the page (popovers, sheets, dialogs) and things that respond to the pointer.

### Shadow Vocabulary
- **Card hairline** (`box-shadow: 0 1px 2px rgb(0 0 0 / 0.05)`, Tailwind `shadow-xs`): resting cards in light theme only.
- **Overlay** (Tailwind `shadow-xl`, with a strong border): popovers, sheets and dialogs.
- **Primary lift** (`box-shadow: 0 4px 14px -3px color-mix(in srgb, var(--primary) 45%, transparent)`): a primary button on hover, together with a 1px rise.
- **Live glow** (`box-shadow: 0 0 18px -5px color-mix(in srgb, var(--primary) 34%, transparent)`, breathing over 4s): a playing stream card while live updates are arriving.

### Named Rules
**The Flat-at-Rest Rule.** Surfaces are flat at rest and separated by tone and hairline borders. Shadows appear for overlays, for hover lift, and for what is live.

## Shapes

Soft, consistent rounding on a 1px border, with concentric nesting (`inner radius ≈ outer radius − padding`) so corner arcs share the same center:
- **16px (`rounded-2xl`):** media/poster cards (`StreamCard`, `PlayRow`, `RecentlyWatchedPanel`, `LibrarySectionDetail`, `ZombieRequestsPanel`) and compact popovers with `12px` (`p-3`) padding so `4–6px` inner posters and blocks nest concentrically; also dialogs and phone bottom sheets.
- **12px (`rounded-xl`):** section cards (`LiveSummaryCard`, analytics panels, settings panels) and inset rows with `8px` (`p-2`) padding.
- **8px (`rounded-lg`):** buttons, inputs and rows inside 16px-padded cards.
- **6px (`rounded-md`):** posters inside 12px-padded media cards, segments inside a segmented control, and bordered tags (`Tag`).
- **Fully round (`rounded-full`):** status badges (`StatusBadge`), avatars and status dots.

### Named Rules
**The Concentric Corners Rule.** Whenever a rounded element sits against a container's padded corners, match the radii by `inner radius ≈ outer radius − padding` (e.g. `rounded-2xl` `16px` + `p-3` `12px` around `rounded-md` `6px` posters/inner blocks; `rounded-xl` `12px` + `p-2` `8px` for inset rows).

Every surface has a 1px border. Form controls use the stronger Field Edge so their boundary meets 3:1.

## Components

### Buttons
Tactile and confident: they rise a pixel on hover, press to 98% on click, and show the focus ring.

Every focusable element uses the same focus token (`--focus-ring`): a 2px pine outline offset by 2px on `:focus-visible`, set once in `app.css`. Text inputs and selects use `--focus-ring` on `:focus` (both pointer click and keyboard focus) so the active field stays clearly marked while typing.
- **Shape:** gently rounded (8px); 32px tall small, 36px default (36px square for icon-only), 44px large.
- **Primary:** tabby orange with spruce ink, plus the primary lift and a warm diagonal sheen on hover. One per view or action group.
- **Secondary / Outline / Ghost:** raised stone, transparent with a strong border, or text-only. For everything that is not the main action, including equal peer actions such as Plex and Jellyfin server rows.
- **Destructive:** soft rose (`danger-wash`) with rose text and a rose border, filling solid rose on hover. Used for irreversible actions behind a confirmation naming the target and its consequences (`ConfirmDestructiveButton` popover for quick confirmations; `Sheet` when input is collected, such as a termination reason).

### Badges
Two distinct primitives so state never reads as static metadata:
- **Status badges (`StatusBadge`):** fully rounded pills (9999px) on a soft background with a dot (pulsing only for live states) and a short status word.
- **Tags (`Tag`):** small bordered chips (6px corners) without a dot, for roles, sign-in methods, media types, codecs, counts and servers (`ServerBadge`). Both primitives render at 12px (`text-xs`) in Montserrat; pass `mono` only for numbers, resolutions, bitrates, or codes. `ServerBadge` uses a neutral surface for every server type paired with a distinct inline glyph so Plex and Jellyfin carry equal visual weight.

### Cards and sections
- **Corner style:** 12px (`rounded-xl`) for section/telemetry cards (`16px` padding); 16px (`rounded-2xl`) with `12px` (`p-3`) padding for media/poster cards so inner `6px` (`rounded-md`) posters and footer blocks stay concentric.
- **Background:** Paper White or Deep Spruce, with a 1px Stone Line or Spruce Line border.
- **Padding:** 16px for section cards, or 12px for media cards and stat tiles on phones.
- **Hover:** an interactive card rises 1px and its border strengthens.
- **Inside a card:** rows are raised stone with an 8px radius (or 6px inside 12px-padded media cards). Avoid stacking further bordered cards inside them.

### Inputs and fields
- **Style:** an 8px radius, a Field Edge border, and the canvas colour as background, so the field reads as a well in the card.
- **Focus:** the border and 2px ring use `--focus-ring` (pine).
- **Label:** Montserrat 600 at 12px above the field. Help text is Inter 12px in Moss Grey.

### Segmented controls
- **Container:** an inline group in a bordered 8px container with 2px padding; scrolls horizontally rather than wrapping when crowded (`SegmentedControl`).
- **Segments:** 6px radius; the active Pine Wash + pine-bordered indicator pill slides smoothly between segments (`220ms ease-out-quart`, instant under reduced motion), with **Pine Ink** active text and transparent inactive segments.
- **Semantics:** defaults to `role="radiogroup"` (`aria-checked`) for filters and time ranges (`7d / 30d / 90d` on Live Activity and user defaults; `all` remains available on user profiles), and supports `role="tablist"` (`aria-selected`) when switching panels, with Arrow / Home / End keyboard navigation.

### Navigation
- **Active item:** expanded links sit on Tabby Wash with primary text (`Ink Spruce` / `Lichen`) and a Tabby Ink icon; the collapsed 68px icon rail centers a Tabby Ink icon inside a Tabby Wash tile (with a compact corner stream-count badge on Live and update dot on Admin); the phone tab bar places the Tabby Ink icon inside a Tabby Wash pill over a bold primary label.
- **Inactive items:** expanded links use Moss Grey turning primary on a raised background on hover; collapsed rail icons and phone inactive labels use muted text.
- **Destinations:** on tablet and desktop (`>= 768px`), admins see Live (with a live-stream count badge when streams are playing), History, Users, Libraries, Year in Review and Admin; viewers see Live, History, Libraries and **Year in Review** (`/wrapped`). On phones (`< 768px`), the bottom bar holds 4 tabs for viewers (Live, History, Libraries, Profile) and 5 for admins (adding Manage), unifying mobile Year in Review access under `/profile`. Expanded desktop/tablet also shows media server status and the user card (linking to `/profile` alongside Quick Preferences, theme toggle and sign-out); the collapsed rail exposes server and live connection status through a compact right-anchored status popover button (shifting to Danger Wash with a rose indicator when degraded) above the theme toggle and user avatar link to `/profile`.

### Page headers
Consistent top chrome via `PageHeader`: an optional `BackLink` (`← Users`, 24px min height, Pine Ink), the Wordmark `<h1>` with inline badges, a concise subtitle carrying counts or context, and one right-aligned actions slot for page-level controls.

### Empty states
Drawn by `EmptyState` (dashed bordered panel for a page or section; compact inline variant inside a card). Always state what is missing and why when helpful (unconfigured server vs active search/server filter vs load error), and offer one clear outline next step when an action exists.

### Timestamps
Drawn by `Timestamp` in monospace tabular figures: relative within the last 24 hours on a shared minute clock when relative timestamps are enabled, absolute date and time otherwise (or always with `absolute` on detail views), with the full date and time in the tooltip.

### Sheets and popovers
- **Sheets:** slide in from the right on wider screens and up from the bottom on phones (and glide back out on close), holding forms and confirmations with consequences.
- **Popovers:** anchor to their trigger for quick details and short confirmations, expanding away from the clicked/tapped side (`data-side`) and tucking back on close (`.miru-popover`; opacity-only under reduced motion).
- **Shared treatment:** both use the overlay shadow and a strong border, and close with Escape or Cancel.

### Stream card (signature)
The heart of Live: poster, title, who is watching on what, LAN or WAN with bitrate, the stream's decision and its source → target codec chain, and a progress bar with time left. The card container itself stays flat at rest (no hover lift) so only its genuinely interactive controls (poster, title/subtitle, viewer link, Terminate) carry hover affordances.
- **Live:** a tabby border glow breathes while the stream is playing and its data is live.
- **Paused:** paused streams rest without the glow.
- **Stale:** when live updates stop (`data-stale="true"`), the card drops its glow, switches to a dashed strong border on the canvas background, dims only the poster image, and labels its state `"Last seen playing / paused / buffering"` so all text keeps 4.5:1 contrast.

### Live status
One honest indicator of this browser's connection: Live, Connecting, Reconnecting or Offline, in the same words in the sidebar, the phone header and on the Live page. When it is not live, the page says how old its data is. Multi-server setups also show per-server status (`Live`, `Polling`, `Reconnecting`, `Offline`, `Unknown`) in `ServerStatusList` on desktop and a `ServerStatusPopover` pill ("2/2 up" or "?/2 unknown", shifting to Danger Wash with rose text when degraded) in the phone header.

### Daily activity chart (`BarChart` / `DailyActivityPanel`)
- **Desktop (`>= 768px`):** defaults to clean single-tone daily bars (`--chart-2`) with tabby (`--chart-1`) peak emphasis, subtle dashed Y-axis reference lines (`0`, mid, max), and a **By viewer** toggle that reveals seamless stacked user bars with click-to-isolate viewer legend chips. Clicking any bar opens its detail popover with viewers and clickable media.
- **Mobile (`< 768px`, `DailyActivityMobile`):** shows a full-width 7-day window starting on the latest week (`<` / `>` paging and a tappable Peak jump when earlier), locks the Y-axis to the full range maximum for honest week-to-week comparison, and renders the selected day's viewers and media inline below the chart instead of in a floating popover.

### Viewing heatmap (signature)
A day-by-hour grid in the heat ramp, with the brand orange as the peak.
- **Desktop (`>= 1024px`, `ViewingHeatmapDesktop`):** organizes 24 UTC hours into four 6-hour quadrants (`00`, `06`, `12`, `18`) with 24px-tall (`h-6`) cells, a right-aligned tabular-mono daily total column, subtle weekly dividers in `30d` mode, a hairline footer readout + intensity legend, and a click popover listing up to 5 plays with a link to History.
- **Compact (`< 1024px`, `ViewingHeatmapMobile`):** fits the entire 24-hour day without horizontal scroll using six 4-hour blocks (`00`…`20`, 36px-tall touch targets) shaded by each block's peak hour, paginates `30d` into 7-day weeks, and opens a bottom `Sheet` to inspect all four exact UTC hours and their plays.

## Do's and Don'ts

### Do:
- **Do** pair every stream-decision colour with its name (Direct Play, Direct Stream, HW Transcode, SW Transcode), on every screen.
- **Do** keep text at 4.5:1 and control boundaries at 3:1 in both themes, and check both themes and 390px width before shipping.
- **Do** use JetBrains Mono with tabular figures for numbers that people compare: bitrates, durations, counts, timestamps.
- **Do** give every irreversible action a confirmation that names the target and its consequences, with a destructive-style confirm button.
- **Do** say when data is not live, and how old it is, instead of letting a stale screen look current.
- **Do** keep touch targets at least 24px, switching dense charts to mobile-native representations (7-day windows, 4-hour blocks) or scrolling wide tables sideways rather than shrinking targets.
- **Do** turn off all decorative motion under reduced motion; the glow may remain as a still border.

### Don't:
- **Don't** use the status colours for decoration, chart series or brand accents.
- **Don't** set interface text below 12px, or use monospace for labels and navigation (chart tick labels are the only 11px exception).
- **Don't** put a glow or breathing animation on anything that is not live.
- **Don't** put two filled buttons of different colours side by side as equals; one primary per group.
- **Don't** nest bordered cards inside cards; use raised rows instead.
- **Don't** use the fill orange (`tabby-orange`) or fill pine (`pine-mist`) for small text; use the ink values.
