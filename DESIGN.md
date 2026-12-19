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

<!-- impeccable:design-map -->
Name: Miru
Colors: primary: tabby-orange #e07a2c; secondary: pine-green #1f4d3a; neutral: cool-stone #f5f7f5; status: direct-play #047857; primary: tabby-orange-dusk #f08a3c; primary: tabby-ink #a84b18 (+28 more in the sidecar)
Fonts: Josefin Sans (wordmark); Montserrat (headline, title, label); Inter (body); JetBrains Mono (reading, data)
Spacing: hairline 2px, tight 6px, group 12px, card 16px, section 20px, gutter-phone 16px, gutter-tablet 24px, gutter-desktop 32px
Radius: segment 6px, control 8px, card 12px, media-card 16px (with 12px padding for concentric inner corners), sheet 16px, pill 9999px
North Star: "The Watchful Tabby"
Rules:
- The Concentric Corners Rule. Inner rounded elements that sit against a container's padded edge share the same corner center (`inner radius ≈ outer radius − padding`): poster/media cards (`StreamCard`, `PlayRow`, `RecentlyWatchedPanel`, `LibrarySectionDetail`, `ZombieRequestsPanel`) and compact popovers use `16px` (`rounded-2xl`) with `12px` (`p-3`) padding around `4–6px` (`rounded-sm`/`rounded-md`) posters and inner blocks; inset rows use `12px` (`rounded-xl`) with `8px` (`p-2`) padding.
- The Status Is Sacred Rule. The four stream-decision colours mean only how a stream is delivered, and they never appear without the decision's name. Use the separate `success` semantic token (`--success` / `--success-soft`) for operational health, connectivity, and confirmation states (`Connected`, `Enabled`, `Delivered`, `Active`, `Live`, save notices, checkmarks), and never reuse `direct-play` outside stream delivery.
- The Glow Means Live Rule. The orange glow and breathing border belong to a stream that is playing *and* whose data is current.
- The Ink, Not Fill, Rule. Orange and pine as text always use their ink values (Tabby Ink / Tabby Ink Dusk, Pine Ink / Pine Ink Dusk), never the fill values (`tabby-orange`, `pine-mist`), so text keeps 4.5:1 in both themes.
- The Twelve-Pixel Floor Rule. No interface text below 12px (`0.75rem`); chart tick labels are the only exception, at 11px (`--text-chart-tick`).
- The Mono Is for Numbers Rule. JetBrains Mono sets numbers, units, durations and codes.
- The Flat-at-Rest Rule. Surfaces are flat at rest and separated by tone and hairline borders.
Elevation:
- Card hairline: 0 1px 2px rgb(0 0 0 / 0.05)
- Overlay (Tailwind shadow-xl, with a strong border): popovers, sheets and dialogs.
- Primary lift: 0 4px 14px -3px color-mix(in srgb, var(--primary) 45%, transparent)
- Live glow: 0 0 18px -5px color-mix(in srgb, var(--primary) 34%, transparent)
Don't:
- Don't use the status colours for decoration, chart series or brand accents.
- Don't set interface text below 12px, or use monospace for labels and navigation (chart tick labels are the only 11px exception).
- Don't put a glow or breathing animation on anything that is not live.
- Don't put two filled buttons of different colours side by side as equals; one primary per group.
- Don't nest bordered cards inside cards; use raised rows instead.
- Don't use the fill orange (`tabby-orange`) or fill pine (`pine-mist`) for small text; use the ink values.
Full: .impeccable/design-full.md (read a section when you need its detail)
