import type {
	TimeFormatPreference,
	WrappedHighlightsDto,
	WrappedStandoutPickDto
} from '$api/types';
import { formatCount, formatDurationSec } from '$lib/utils';

export type WrappedHighlightKind =
	| 'instantWatch'
	| 'longestUnbroken'
	| 'movieMarathon'
	| 'favoriteDecade'
	| 'nightOwl';

export interface WrappedHighlightMediaRef {
	ratingKey: string;
	title: string;
	mediaAvailable?: boolean | null;
}

export interface WrappedHighlightCard {
	kind: WrappedHighlightKind;
	label: string;
	title: string;
	metric: string;
	secondary?: string | null;
	media?: WrappedHighlightMediaRef;
}

/**
 * Reads the browser's current IANA timezone identifier (e.g. `America/New_York`).
 * Returns `null` if unavailable or invalid so callers can cleanly omit `?tz=`.
 */
export function resolveBrowserTimeZone(): string | null {
	try {
		const tz = Intl.DateTimeFormat().resolvedOptions().timeZone;
		if (typeof tz !== 'string') return null;
		const trimmed = tz.trim();
		return trimmed.length > 0 ? trimmed : null;
	} catch {
		return null;
	}
}

export function formatArrivalDeltaSec(deltaSec: number): string {
	const safeSec = Math.max(0, Math.round(deltaSec));
	if (safeSec < 60) return 'under 1m';
	if (safeSec < 3_600) return `${Math.max(1, Math.round(safeSec / 60))}m`;
	if (safeSec < 86_400) return `${Math.max(1, Math.round(safeSec / 3_600))}h`;
	return `${Math.max(1, Math.round(safeSec / 86_400))}d`;
}

export function formatArrivalDeltaHours(hours: number): string {
	return formatArrivalDeltaSec(Math.max(0, hours) * 3_600);
}

/**
 * Formats a transparent, factual reason chip for a confidence-gated Standout Pick.
 * Never fabricates a multi-watch `#1 Top Movie` claim.
 */
export function formatStandoutReason(pick: WrappedStandoutPickDto): string {
	switch (pick.reasonCode) {
		case 'instant_watch': {
			const arrival =
				pick.arrivalDeltaHours != null && Number.isFinite(pick.arrivalDeltaHours)
					? `Watched ${formatArrivalDeltaHours(pick.arrivalDeltaHours)} after arrival`
					: 'Watched right after arrival';
			return pick.sessionCount === 1 ? `${arrival} · single sitting` : arrival;
		}
		case 'scene_replay':
			return 'Watched + replayed favorite scenes';
		case 'unbroken_watch':
			return pick.sessionCount === 1
				? `Single sitting · ${formatDurationSec(pick.watchDurationSec)}`
				: `Unbroken watch · ${formatDurationSec(pick.watchDurationSec)}`;
	}
}

/**
 * Formats a backend `HH:mm` local finish time according to the user's 12h/24h preference.
 */
export function formatNightOwlTime(
	localTime: string,
	timeFormat: TimeFormatPreference = '12h'
): string {
	const trimmed = localTime.trim();
	const match = /^(\d{1,2}):(\d{2})$/.exec(trimmed);
	if (!match) return trimmed;
	const hour = Number.parseInt(match[1], 10);
	const minute = match[2];
	if (Number.isNaN(hour) || hour < 0 || hour > 23) return trimmed;
	if (timeFormat === '24h') {
		return `${String(hour).padStart(2, '0')}:${minute}`;
	}
	const hour12 = hour % 12 === 0 ? 12 : hour % 12;
	const period = hour < 12 ? 'AM' : 'PM';
	return `${hour12}:${minute} ${period}`;
}

export function formatMarathonDate(windowStartMs: number): string {
	try {
		return new Intl.DateTimeFormat(undefined, { month: 'short', day: 'numeric' }).format(
			new Date(windowStartMs)
		);
	} catch {
		return new Date(windowStartMs).toISOString().slice(0, 10);
	}
}

export function buildHighlightCards(
	highlights: WrappedHighlightsDto | null | undefined,
	options: { timeFormat?: TimeFormatPreference } = {}
): WrappedHighlightCard[] {
	if (!highlights) return [];
	const cards: WrappedHighlightCard[] = [];

	if (highlights.instantWatch) {
		const iw = highlights.instantWatch;
		cards.push({
			kind: 'instantWatch',
			label: 'Most Anticipated',
			title: iw.title,
			metric: `Watched ${formatArrivalDeltaSec(iw.arrivalDeltaSec)} after arrival`,
			media: {
				ratingKey: iw.ratingKey,
				title: iw.title,
				mediaAvailable: iw.mediaAvailable
			}
		});
	}

	if (highlights.longestUnbroken) {
		const lu = highlights.longestUnbroken;
		const durationSec = lu.durationSec > 0 ? lu.durationSec : lu.watchDurationSec;
		cards.push({
			kind: 'longestUnbroken',
			label: 'Longest Unbroken',
			title: lu.title,
			metric: `${formatDurationSec(durationSec)} · single sitting`,
			media: {
				ratingKey: lu.ratingKey,
				title: lu.title,
				mediaAvailable: lu.mediaAvailable
			}
		});
	}

	if (highlights.movieMarathon) {
		const mm = highlights.movieMarathon;
		const titlePreview = mm.titles.slice(0, 3).join(', ');
		const extraCount = mm.titles.length > 3 ? ` +${mm.titles.length - 3}` : '';
		cards.push({
			kind: 'movieMarathon',
			label: 'Movie Marathon',
			title: `${formatCount(mm.movieCount, 'movie', 'movies')} in 24h`,
			metric: `${formatMarathonDate(mm.windowStartMs)} · ${formatDurationSec(mm.totalWatchDurationSec)}`,
			secondary: titlePreview ? `${titlePreview}${extraCount}` : null
		});
	}

	if (highlights.favoriteDecade) {
		const fd = highlights.favoriteDecade;
		const span =
			fd.oldestYear > 0 && fd.newestYear > 0
				? fd.oldestYear === fd.newestYear
					? String(fd.oldestYear)
					: `${fd.oldestYear}–${fd.newestYear}`
				: null;
		cards.push({
			kind: 'favoriteDecade',
			label: 'Favorite Era',
			title: fd.label,
			metric: span
				? `${formatCount(fd.movieCount, 'film', 'films')} · ${span}`
				: formatCount(fd.movieCount, 'film', 'films')
		});
	}

	if (highlights.nightOwl) {
		const no = highlights.nightOwl;
		cards.push({
			kind: 'nightOwl',
			label: 'Night Owl Feature',
			title: no.title,
			metric: `Finished at ${formatNightOwlTime(no.localTime, options.timeFormat)}`,
			media: {
				ratingKey: no.ratingKey,
				title: no.title,
				mediaAvailable: no.mediaAvailable
			}
		});
	}

	return cards;
}
