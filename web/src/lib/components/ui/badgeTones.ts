/** Colours shared by StatusBadge and Tag. Stream-decision tones mean only how a stream is delivered; use `success` for operational health and confirmation states (DESIGN.md). */
export const BADGE_FILLS = {
	neutral: 'bg-elevated text-fg-secondary',
	primary: 'bg-primary-soft text-primary-text',
	accent: 'bg-accent-soft text-accent-hi',
	'direct-play': 'bg-direct-play-soft text-direct-play',
	'direct-stream': 'bg-direct-stream-soft text-direct-stream',
	'hw-transcode': 'bg-hw-transcode-soft text-hw-transcode',
	'sw-transcode': 'bg-sw-transcode-soft text-sw-transcode',
	success: 'bg-success-soft text-success',
	warning: 'bg-warning-soft text-warning',
	danger: 'bg-danger-soft text-danger'
} as const;

export type BadgeTone = keyof typeof BADGE_FILLS;

/** Tags carry a border in their tone; status badges do not */
export const TAG_BORDERS: Record<BadgeTone, string> = {
	neutral: 'border-border',
	primary: 'border-primary/50',
	accent: 'border-accent/50',
	'direct-play': 'border-direct-play/40',
	'direct-stream': 'border-direct-stream/40',
	'hw-transcode': 'border-hw-transcode/40',
	'sw-transcode': 'border-sw-transcode/40',
	success: 'border-success/40',
	warning: 'border-warning/40',
	danger: 'border-danger/40'
};

export const BADGE_TEXT = 'text-xs font-semibold leading-none whitespace-nowrap';
export const badgeCase = (mono: boolean) =>
	mono ? 'font-mono normal-case tracking-normal' : 'font-heading normal-case tracking-normal';
