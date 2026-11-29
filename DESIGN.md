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
  warning-amber: "#694e00"
  danger-rose: "#d4174a"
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
    backgroundColor: "#fff1f2"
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
    textColor: "{colors.pine-green}"
    typography: "{typography.data}"
    rounded: "{rounded.segment}"
    padding: "4px 10px"
  badge:
    backgroundColor: "{colors.stone-raised}"
    textColor: "{colors.moss-grey}"
    rounded: "{rounded.pill}"
    padding: "2px 10px"
  nav-item-active:
    backgroundColor: "{colors.tabby-wash}"
    textColor: "{colors.tabby-ink}"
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

In code the pine family is still named `--accent-cyan` / `cyan`; it is pine green, not cyan.

### Primary
- **Tabby Orange** (`tabby-orange`, `tabby-orange-dusk` in dark): the brand accent and the colour of "act here". Primary buttons, the active page in navigation, the live-stream glow and the progress of a playing stream. Fills only; text in this hue uses Tabby Ink.
- **Tabby Ink** (`tabby-ink`, `tabby-ink-dusk` in dark): orange text and icons that must pass 4.5:1, such as the active nav label and highlighted values.
- **Tabby Wash** (`tabby-wash`, `tabby-wash-dusk` in dark): the soft orange background behind active navigation and orange badges.

### Secondary
- **Pine Green** (`pine-green`; `pine-mist` in dark): the quieter brand colour for fills, focus rings (`--focus-ring`), borders and toggles. In dark it lightens to Pine Mist so non-text indicators stay above 3:1 on spruce.
- **Pine Ink** (`pine-ink`, `pine-ink-dusk` in dark; `--accent-cyan-hi` in code): pine text and icons (links, active segments, highlighted metrics) that must pass 4.5:1 in both themes (`9.58:1` on `pine-wash-dusk`).
- **Pine Wash** (`pine-wash`, `pine-wash-dusk` in dark): the background of active segments and pine badges.

### Status (semantic, never decorative)
- **Direct Play** (`direct-play`), **Direct Stream** (`direct-stream`), **HW Transcode** (`hw-transcode`), **SW Transcode** (`sw-transcode`): how a stream is delivered. Each has a soft background variant and a lighter dark-theme value in `app.css`.
- **Warning Amber** (`warning-amber`) and **Danger Rose** (`danger-rose`): reconnecting, stale or failing states; destructive actions.

### Data
- **Chart series** (`--chart-1`…`--chart-4`): tabby, steel, heather, plum, in that fixed order. They identify series only, never status, and every pair is distinguishable for colour-blind viewers.
- **Heat ramp** (`--heat-1`…`--heat-4`): the viewing heatmap, fewest to most plays. Every step is at least 3:1 against an empty cell in both themes, so one play never looks like none.

### Neutral
- **Cool Stone** / **Forest Floor** (`cool-stone`, `forest-floor`): the page canvas in light and dark.
- **Paper White** / **Deep Spruce** (`paper-white`, `deep-spruce`): cards and sections.
- **Stone Raised** / **Spruce Raised** (`stone-raised`, `spruce-raised`): rows inside cards, secondary buttons, neutral badges.
- **Ink Spruce** / **Lichen** (`ink-spruce`, `lichen`): primary text.
- **Moss Grey** (`moss-grey`, `moss-grey-dusk` in dark): secondary text, at least 6:1 on every surface. Muted text (`--subtle-fg`) is a step lighter, for hints and inactive navigation.
- **Stone Line** / **Spruce Line** (`stone-line`, `spruce-line`): borders and dividers.
- **Field Edge** (`field-edge`, `field-edge-dusk` in dark): the border of inputs and other form controls, at least 3:1 against cards and the page.

### Named Rules
**The Status Is Sacred Rule.** The four stream-decision colours mean only how a stream is delivered, and they never appear without the decision's name. No decorative use, no chart series in green or teal.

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
**The Twelve-Pixel Floor Rule.** No interface text below 12px (0.75rem); chart tick labels are the only exception, at 11px. Today's 9–11px labels and badges are being brought up to this floor (MRU-107).

**The Mono Is for Numbers Rule.** JetBrains Mono sets numbers, units, durations and codes. Labels, badges and navigation use Montserrat or Inter, in sentence case or title case, with uppercase reserved for short status words.

## Layout

The app shell changes with width:
- **Phone (under 768px):** a sticky header with the logo, server status, live status and user menu; content; and a bottom tab bar.
- **Tablet (768–1023px):** an icon-and-label rail on the left.
- **Desktop (1024px and up):** a 240px sidebar with navigation, media server status and the user card.

Content sits in a `<main>` capped at 1440px, with 16px, 24px and 32px gutters on phone, tablet and desktop. Sections stack with a 20px gap; cards in a grid sit 12–16px apart.

- **Stat tiles:** 2 per row, 4 from 1024px.
- **Stream cards:** 1 column, 2 from 1280px.
- **Analytics panels:** 1 column, then 2 or 3.
- **Container queries:** a component that lives inside a grid lays itself out by its own width, not the window's. The stream card puts its badges beside the title only when the card is at least 32rem wide.
- **Wide data:** at phone width the heatmap and tables scroll sideways inside their card, keeping 24px touch targets, rather than shrink.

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

Soft, consistent rounding on a 1px border:
- **12px:** cards and sections.
- **8px:** buttons, inputs and rows inside cards. A few inputs still use 12px; converge on 8px.
- **6px:** segments inside a segmented control.
- **16px:** the top of a phone bottom sheet.
- **Fully round:** badges, avatars and status dots.

Every surface has a 1px border. Form controls use the stronger Field Edge so their boundary meets 3:1.

## Components

### Buttons
Tactile and confident: they rise a pixel on hover, press to 98% on click, and show the focus ring.

Every focusable element uses the same focus token (`--focus-ring`): a 2px pine outline offset by 2px on `:focus-visible`, set once in `app.css`. Text inputs and selects use the same `--focus-ring` token on `:focus` (both pointer click and keyboard focus) so the active field stays clearly marked while typing.
- **Shape:** gently rounded (8px); 32px tall small, 36px default, 44px large.
- **Primary:** tabby orange with spruce ink, plus the primary lift and a warm diagonal sheen on hover. One per view or action group.
- **Pine:** pine green with white text, the same lift and sheen. For a confident secondary action, never beside a primary as an equal.
- **Secondary / Outline / Ghost:** raised stone, transparent with a strong border, or text-only. For everything that is not the main action.
- **Destructive:** soft rose with rose text and a rose border, filling solid rose on hover. Used for actions that cannot be undone, and always behind a confirmation that names the target and its consequences.

### Badges
Small rounded pills on a soft background.
- **Status badges** carry a dot (which pulses only for live states) and a short status word.
- **Tags** (role, sign-in method, media type, codec) carry no dot; codec and server tags use monospace.
- Status badges are pills with a dot (`StatusBadge`); tags are small bordered chips without one (`Tag`), so shape alone tells them apart. Both currently render at 10px pending MRU-107's 12px floor pass.

### Cards and sections
- **Corner style:** 12px.
- **Background:** Paper White or Deep Spruce, with a 1px Stone Line or Spruce Line border.
- **Padding:** 16px, or 12px for stat tiles on phones.
- **Hover:** an interactive card rises 1px and its border strengthens.
- **Inside a card:** rows are raised stone with an 8px radius. Avoid stacking further bordered cards inside them.

### Inputs and fields
- **Style:** an 8px radius, a Field Edge border, and the canvas colour as background, so the field reads as a well in the card.
- **Focus:** the border turns pine, with a 2px pine ring.
- **Label:** Montserrat 600 at 12px above the field. Help text is Inter 12px in Moss Grey.

### Segmented controls
- **Container:** an inline group in a bordered 8px container with 2px padding.
- **Segments:** 6px radius.
- **Active segment:** pine wash with pine text and a pine border.
- **Inactive segments:** text only.
- **Use:** time ranges (7d / 30d / 90d / all) and other small sets of views, all drawn by `SegmentedControl`.

### Navigation
- **Active item:** Montserrat titles on a tabby wash, with Tabby Ink text and icon.
- **Inactive items:** muted text, turning Ink Spruce on a raised background on hover.
- **Desktop sidebar:** lists Live (with a live-stream count), History, Users, Libraries and Admin, then media server status and the user card.
- **Phone tab bar:** the same five destinations with icons and short labels; the active tab gets a tabby wash pill.

### Sheets and popovers
- **Sheets:** slide in from the right on wider screens and up from the bottom on phones, holding forms and confirmations with consequences.
- **Popovers:** anchor to their trigger for quick details and short confirmations.
- **Shared treatment:** both use the overlay shadow and a strong border, and close with Escape or Cancel.

### Stream card (signature)
The heart of Live: poster, title, who is watching on what, LAN or WAN with bitrate, the stream's decision and its source → target codec chain, and a progress bar with time left.
- **Live:** a tabby border glow breathes while the stream is playing and its data is live.
- **Paused:** paused streams rest without the glow.
- **Stale:** when live updates stop, the card dims and stills.

### Live status
One honest indicator of this browser's connection: Live, Connecting, Reconnecting or Offline, in the same words in the sidebar, the phone header and on the Live page. When it is not live, the page says how old its data is.

### Viewing heatmap (signature)
A day-by-hour grid in the heat ramp, with the brand orange as the peak. Every cell is a button that names its hour and play count. Rows keep a 24px pitch, and on phones the grid scrolls sideways with the day labels pinned.

## Do's and Don'ts

### Do:
- **Do** pair every stream-decision colour with its name (Direct Play, Direct Stream, HW Transcode, SW Transcode), on every screen.
- **Do** keep text at 4.5:1 and control boundaries at 3:1 in both themes, and check both themes and 390px width before shipping.
- **Do** use JetBrains Mono with tabular figures for numbers that people compare: bitrates, durations, counts, timestamps.
- **Do** give every irreversible action a confirmation that names the target and its consequences, with a destructive-style confirm button.
- **Do** say when data is not live, and how old it is, instead of letting a stale screen look current.
- **Do** keep touch targets at least 24px, scrolling wide data sideways on phones rather than shrinking it.
- **Do** turn off all decorative motion under reduced motion; the glow may remain as a still border.

### Don't:
- **Don't** use the status colours for decoration, chart series or brand accents.
- **Don't** set interface text below 12px, or use monospace for labels and navigation (MRU-107 brings the current exceptions up).
- **Don't** put a glow or breathing animation on anything that is not live.
- **Don't** put two filled buttons of different colours side by side as equals; one primary per group.
- **Don't** nest bordered cards inside cards; use raised rows instead.
- **Don't** use the fill orange (`tabby-orange`) or fill pine for small text; use the ink values.
