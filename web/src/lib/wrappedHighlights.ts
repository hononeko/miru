import type {
	AnalyticsMetricPreference,
	TimeFormatPreference,
	WrappedHighlightsDto,
	WrappedPatternDto,
	WrappedPatternFamily,
	WrappedPatternTheme,
	WrappedStandoutPickDto,
	WrappedStatsResponse
} from '$api/types';
import { formatDurationSec } from '$lib/format/datetime';
import { formatCount } from '$lib/format/numbers';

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
	serverId?: string | null;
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

/**
 * Resolves the effective IANA timezone for Personal Wrapped requests:
 * explicit Profile timezone preference takes precedence over browser auto-detection.
 */
export function resolveEffectiveTimeZone(preferredTimeZone?: string | null): string | null {
	const preferred = typeof preferredTimeZone === 'string' ? preferredTimeZone.trim() : '';
	if (preferred.length > 0) return preferred;
	return resolveBrowserTimeZone();
}

/**
 * Shared routeCache key for Year in Review payloads so `/wrapped` and `/profile`
 * reuse the same cached snapshot with zero redundant backend requests.
 */
export function buildWrappedCacheKey(
	year: number,
	metric: AnalyticsMetricPreference,
	scopeKey: string,
	tz: string | null
): string {
	return `wrapped:${year}:${metric}:${scopeKey}:${tz ?? 'utc'}`;
}

/**
 * Shared routeCache key for Timely Personal Highlights (`/api/v1/stats/highlights/current`),
 * scoped to the viewer and effective IANA time zone.
 */
export function buildPersonalHighlightsCacheKey(scopeKey: string, tz: string | null): string {
	return `highlights:current:${scopeKey}:${tz ?? 'utc'}`;
}

export const HIGHLIGHTS_DISMISSED_STORAGE_KEY = 'miru:highlights-dismissed';

/**
 * Resolves the principal-scoped cache key segment for Timely Personal Highlights.
 * Returns `null` when the viewer is unauthenticated, unlinked, or has no linked media users.
 */
export function resolvePersonalHighlightsScopeKey(authState: {
	authMode?: string;
	authenticated: boolean;
	isUnlinkedUser: boolean;
	principal: {
		accountId?: string | null;
		linkedMediaUserIds?: ReadonlyArray<string> | null;
	} | null;
}): string | null {
	if (!authState.authenticated || authState.isUnlinkedUser) {
		return null;
	}
	const linkedIds = authState.principal?.linkedMediaUserIds ?? [];
	if (linkedIds.length === 0) return null;
	return authState.principal?.accountId ?? linkedIds[0] ?? 'self';
}

/**
 * Reads the dismissed Timely Highlights `windowKey` from `localStorage`, returning `null`
 * when unset or storage is unavailable.
 */
export function readDismissedHighlightsWindowKey(): string | null {
	try {
		const raw = localStorage.getItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY)?.trim();
		return raw && raw.length > 0 ? raw : null;
	} catch {
		return null;
	}
}

/**
 * Persists a dismissed Timely Highlights `windowKey` so the Dashboard peek stays quiet
 * until the next calendar window arrives.
 */
export function writeDismissedHighlightsWindowKey(windowKey: string): void {
	const trimmed = windowKey.trim();
	if (!trimmed) return;
	try {
		localStorage.setItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY, trimmed);
	} catch {
		// Ignore storage errors (private browsing / restricted storage).
	}
}

/**
 * Clears the dismissed Timely Highlights `windowKey` from `localStorage` so the Dashboard
 * peek becomes visible again for the current calendar window.
 */
export function clearDismissedHighlightsWindowKey(): void {
	try {
		localStorage.removeItem(HIGHLIGHTS_DISMISSED_STORAGE_KEY);
	} catch {
		// Ignore storage errors (private browsing / restricted storage).
	}
}

export const KIND_EYEBROW_FALLBACKS: Readonly<Record<string, string>> = {
	all_time_milestone: 'Milestone',
	record_year: 'Record Year',
	director_obsession: 'Director Spotlight',
	frequent_face: 'Frequent Face',
	studio_affinity: 'Favorite Studio',
	timely_festive_studio: 'Festive Studio',
	longest_streak: 'Watch Streak',
	evergreen_recent_streak: 'Active Streak',
	dry_spell_comeback: 'Comeback',
	movie_marathon: 'Movie Marathon',
	movieMarathon: 'Movie Marathon',
	timely_winter_marathon: 'Winter Marathon',
	timely_new_year_marathon: 'New Year Marathon',
	timely_winter_long_night_epics: 'Winter Epic',
	multi_sitting_epic: 'Epic Watch',
	season_speedrun: 'Speedrun',
	instant_watch: 'Instant Watch',
	instantWatch: 'Most Anticipated',
	cinema_4k_ratio: '4K Cinema',
	device_loyalty: 'Favorite Screen',
	device_screen_hopper: 'Multi-Screen',
	away_from_home: 'On the Road',
	timely_summer_on_the_road: 'On the Road',
	timely_festive_away_from_home: 'On the Road',
	timely_festive_cozy_week: 'Festive Season',
	evergreen_mood_phase: 'Current Mood',
	evergreen_watch_pace: 'Watch Pace',
	evergreen_genre_shift: 'Genre Shift',
	genre_shift: 'Genre Shift',
	yoy_pace: 'Year over Year',
	timely_season_delta: 'Seasonal Pace',
	timely_festive_december_lift: 'December Lift',
	seasonal_format_shift: 'Format Shift',
	annual_ritual: 'Annual Ritual',
	busiest_single_day: 'Busiest Day',
	movie_completion_rate: 'Completion Rate',
	season_finisher: 'Season Finisher',
	night_owl: 'Night Owl',
	nightOwl: 'Night Owl',
	timely_summer_night_shift: 'Late Nights',
	timely_halloween_midnight: 'Midnight Watch',
	occasion_nye_midnight: 'Midnight Watch',
	clockwork_slot: 'Clockwork Habit',
	longest_unbroken: 'Single Sitting',
	longestUnbroken: 'Longest Unbroken',
	dust_collector: 'From the Vault',
	long_time_no_see: 'Revisit',
	multi_year_slow_burn: 'Slow Burn',
	widest_time_jump: 'Time Jump',
	favorite_decade: 'Favorite Era',
	favoriteDecade: 'Favorite Era',
	data_streamed: 'Data Streamed',
	signature_genre: 'Signature Genre',
	discovery_rate: 'New Discoveries',
	new_release_explorer: 'New Discoveries',
	year_bookends: 'Year Bookends',
	peak_season: 'Peak Season',
	holiday_cozy_week: 'Festive Season',
	occasion_holiday_cozy_week: 'Festive Season',
	halloween_week_binge: 'Spooky Season',
	occasion_halloween_week: 'Spooky Season',
	valentines_day: 'Valentine’s Day',
	occasion_valentines_double_feature: 'Valentine’s Day'
};

/**
 * Resolves the eyebrow label for a highlight card, preferring the
 * backend-provided `eyebrow` and falling back cleanly from `kind`.
 */
export function formatPatternEyebrow(
	eyebrow: string | null | undefined,
	kind: string | null | undefined
): string {
	const explicit = eyebrow?.trim();
	if (explicit) return explicit;
	const normalizedKind = kind?.trim();
	if (!normalizedKind) return 'Highlight';
	const mapped = KIND_EYEBROW_FALLBACKS[normalizedKind];
	if (mapped) return mapped;
	const cleaned = normalizedKind
		.replace(/^(timely_|occasion_|evergreen_)/, '')
		.replace(/[_-]+/g, ' ')
		.trim();
	return cleaned.length > 0 ? cleaned : 'Highlight';
}

/**
 * Resolves a safe same-origin Miru artwork proxy URL for a highlight card's mini-poster thumbnail.
 * Returns `null` when no thumbnail metadata is present so callers fall back to the per-kind icon badge.
 */
export function resolvePatternPosterSrc(
	mediaRef:
		| {
				ratingKey?: string | null;
				thumbUrl?: string | null;
				thumbPath?: string | null;
		  }
		| null
		| undefined
): string | null {
	if (!mediaRef) return null;
	const explicitUrl = mediaRef.thumbUrl?.trim();
	if (explicitUrl && explicitUrl.startsWith('/api/v1/')) {
		return explicitUrl;
	}
	const thumbPath = mediaRef.thumbPath?.trim();
	if (!thumbPath) return null;
	if (thumbPath.startsWith('/api/v1/')) {
		return thumbPath;
	}
	const ratingKey = mediaRef.ratingKey?.trim();
	if (!ratingKey) return null;
	return `/api/v1/media/${encodeURIComponent(ratingKey)}/thumb`;
}

const FALLBACK_IANA_TIME_ZONES: ReadonlyArray<string> = [
	'UTC',
	'Pacific/Honolulu',
	'America/Anchorage',
	'America/Los_Angeles',
	'America/Denver',
	'America/Phoenix',
	'America/Chicago',
	'America/New_York',
	'America/Halifax',
	'America/Sao_Paulo',
	'Atlantic/Reykjavik',
	'Europe/London',
	'Europe/Dublin',
	'Europe/Lisbon',
	'Europe/Paris',
	'Europe/Berlin',
	'Europe/Amsterdam',
	'Europe/Madrid',
	'Europe/Rome',
	'Europe/Stockholm',
	'Europe/Warsaw',
	'Europe/Athens',
	'Europe/Helsinki',
	'Europe/Istanbul',
	'Africa/Johannesburg',
	'Asia/Dubai',
	'Asia/Kolkata',
	'Asia/Bangkok',
	'Asia/Singapore',
	'Asia/Hong_Kong',
	'Asia/Shanghai',
	'Asia/Seoul',
	'Asia/Tokyo',
	'Australia/Perth',
	'Australia/Adelaide',
	'Australia/Sydney',
	'Pacific/Auckland'
];

let cachedSupportedTimeZonesFn: ((key: string) => string[]) | undefined | null = null;
let cachedBaseTimeZones: string[] | null = null;
let cachedBaseTimeZoneSet: Set<string> | null = null;

function compareTimeZoneAscii(a: string, b: string): number {
	return a < b ? -1 : a > b ? 1 : 0;
}

function getBaseSupportedTimeZones(): { sorted: string[]; set: Set<string> } {
	const intlWithSupported = Intl as typeof Intl & {
		supportedValuesOf?: (key: string) => string[];
	};
	const currentFn =
		typeof intlWithSupported.supportedValuesOf === 'function'
			? intlWithSupported.supportedValuesOf
			: undefined;
	if (cachedBaseTimeZones !== null && cachedBaseTimeZoneSet !== null && cachedSupportedTimeZonesFn === currentFn) {
		return { sorted: cachedBaseTimeZones, set: cachedBaseTimeZoneSet };
	}

	let base: readonly string[];
	try {
		const values = currentFn ? currentFn.call(Intl, 'timeZone') : [];
		base = values.length > 0 ? values : FALLBACK_IANA_TIME_ZONES;
	} catch {
		base = FALLBACK_IANA_TIME_ZONES;
	}
	const set = new Set<string>(base);
	set.add('UTC');
	const sorted = Array.from(set).sort(compareTimeZoneAscii);
	cachedSupportedTimeZonesFn = currentFn;
	cachedBaseTimeZones = sorted;
	cachedBaseTimeZoneSet = set;
	return { sorted, set };
}

/**
 * Returns a sorted list of supported IANA time zone identifiers using `Intl.supportedValuesOf('timeZone')`
 * when available, falling back to a curated list in older runtimes. Always includes any non-empty
 * entries from `extraZones` (such as the browser's detected zone or a saved preference) and `UTC`.
 */
export function getSupportedTimeZones(
	extraZones: ReadonlyArray<string | null | undefined> = []
): string[] {
	const { sorted, set } = getBaseSupportedTimeZones();
	let missing: string[] | null = null;
	for (const zone of extraZones) {
		const trimmed = typeof zone === 'string' ? zone.trim() : '';
		if (trimmed.length > 0 && !set.has(trimmed)) {
			if (missing === null) missing = [];
			if (!missing.includes(trimmed)) missing.push(trimmed);
		}
	}
	if (missing === null) {
		return sorted;
	}
	return [...sorted, ...missing].sort(compareTimeZoneAscii);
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

export function formatMarathonDate(windowStartMs: number, timeZone?: string | null): string {
	const tz = typeof timeZone === 'string' && timeZone.trim().length > 0 ? timeZone.trim() : undefined;
	try {
		return new Intl.DateTimeFormat(undefined, {
			month: 'short',
			day: 'numeric',
			...(tz ? { timeZone: tz } : {})
		}).format(new Date(windowStartMs));
	} catch {
		return new Date(windowStartMs).toISOString().slice(0, 10);
	}
}

export function buildHighlightCards(
	highlights: WrappedHighlightsDto | null | undefined,
	options: { timeFormat?: TimeFormatPreference; timeZone?: string | null } = {}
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
				mediaAvailable: iw.mediaAvailable,
				serverId: iw.serverId ?? null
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
				mediaAvailable: lu.mediaAvailable,
				serverId: lu.serverId ?? null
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
			metric: `${formatMarathonDate(mm.windowStartMs, options.timeZone)} · ${formatDurationSec(mm.totalWatchDurationSec)}`,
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
				mediaAvailable: no.mediaAvailable,
				serverId: no.serverId ?? null
			}
		});
	}

	return cards;
}

export interface WrappedDeckMediaRef {
	serverId?: string | null;
	ratingKey: string;
	mediaType?: string | null;
	title: string;
	year?: number | null;
	thumbUrl?: string | null;
	thumbPath?: string | null;
	mediaAvailable?: boolean | null;
}

export interface WrappedDeckCard {
	id: string;
	kind: string | null;
	eyebrow: string;
	headline: string;
	subtitle: string;
	metricLabel: string;
	theme: WrappedPatternTheme | null;
	family: WrappedPatternFamily | null;
	mediaRef: WrappedDeckMediaRef | null;
}

export interface WrappedPatternThemeAccent {
	theme: WrappedPatternTheme | null;
	borderClass: string;
	iconWrapClass: string;
	metricClass: string;
}

const NEUTRAL_PATTERN_ACCENT: WrappedPatternThemeAccent = {
	theme: null,
	borderClass: 'border-border',
	iconWrapClass: 'bg-elevated text-fg-secondary',
	metricClass: 'text-accent-hi'
};

const PATTERN_THEME_ACCENTS: Readonly<Record<WrappedPatternTheme, WrappedPatternThemeAccent>> = {
	festive: {
		theme: 'festive',
		borderClass: 'border-accent/35',
		iconWrapClass: 'bg-accent-soft text-accent-hi',
		metricClass: 'text-accent-hi'
	},
	halloween: {
		theme: 'halloween',
		borderClass: 'border-primary/35',
		iconWrapClass: 'bg-primary-soft text-primary-text',
		metricClass: 'text-primary-text'
	},
	valentines: {
		theme: 'valentines',
		borderClass: 'border-chart-3/35',
		iconWrapClass: 'bg-elevated text-chart-3',
		metricClass: 'text-chart-3'
	},
	new_year: {
		theme: 'new_year',
		borderClass: 'border-primary/35',
		iconWrapClass: 'bg-primary-soft text-primary-text',
		metricClass: 'text-primary-text'
	},
	spring: {
		theme: 'spring',
		borderClass: 'border-accent/30',
		iconWrapClass: 'bg-accent-soft text-accent-hi',
		metricClass: 'text-accent-hi'
	},
	summer: {
		theme: 'summer',
		borderClass: 'border-primary/30',
		iconWrapClass: 'bg-primary-soft text-primary-text',
		metricClass: 'text-primary-text'
	},
	autumn: {
		theme: 'autumn',
		borderClass: 'border-primary/30',
		iconWrapClass: 'bg-primary-soft text-primary-text',
		metricClass: 'text-primary-text'
	},
	winter: {
		theme: 'winter',
		borderClass: 'border-chart-2/35',
		iconWrapClass: 'bg-elevated text-chart-2',
		metricClass: 'text-chart-2'
	}
};

/**
 * Resolves subtle, DESIGN.md-compliant ink and border tokens for a pattern's seasonal/occasion theme.
 * All ink/surface pairings satisfy WCAG 2.2 AA (>= 4.5:1) in both light and dark themes.
 */
export function getPatternThemeAccent(
	theme: WrappedPatternDto['theme'] | null | undefined
): WrappedPatternThemeAccent {
	if (!theme) return NEUTRAL_PATTERN_ACCENT;
	return PATTERN_THEME_ACCENTS[theme] ?? NEUTRAL_PATTERN_ACCENT;
}

/**
 * Builds the unified "Highlights & Patterns" deck for Personal Wrapped.
 * - Prefers scored `wrapped.patterns` when present on the response.
 * - Returns `[]` when `wrapped.patterns` is explicitly empty (`[]`), omitting the deck cleanly.
 * - Falls back gracefully to legacy `wrapped.highlights` cards only when `wrapped.patterns` is absent (`null`/`undefined`).
 */
export function buildHighlightsAndPatternsDeck(
	wrapped: Pick<WrappedStatsResponse, 'patterns' | 'highlights'> | null | undefined,
	options: { timeFormat?: TimeFormatPreference; timeZone?: string | null } = {}
): WrappedDeckCard[] {
	if (!wrapped) return [];

	if (Array.isArray(wrapped.patterns)) {
		return wrapped.patterns.map((pattern) => ({
			id: pattern.id,
			kind: pattern.kind ?? null,
			eyebrow: formatPatternEyebrow(pattern.eyebrow, pattern.kind),
			headline: pattern.headline,
			subtitle: pattern.subtitle,
			metricLabel: pattern.metricLabel,
			theme: pattern.theme ?? null,
			family: pattern.family,
			mediaRef: pattern.mediaRef
				? {
						serverId: pattern.mediaRef.serverId || null,
						ratingKey: pattern.mediaRef.ratingKey,
						mediaType: pattern.mediaRef.mediaType,
						title: pattern.mediaRef.title,
						year: pattern.mediaRef.year,
						thumbUrl: pattern.mediaRef.thumbUrl ?? null,
						thumbPath: pattern.mediaRef.thumbPath ?? null,
						mediaAvailable: pattern.mediaRef.mediaAvailable
					}
				: null
		}));
	}

	return buildHighlightCards(wrapped.highlights, options).map((card) => ({
		id: `legacy:${card.kind}`,
		kind: card.kind,
		eyebrow: formatPatternEyebrow(card.label, card.kind),
		headline: card.title,
		subtitle: card.secondary ?? '',
		metricLabel: card.metric,
		theme: null,
		family: null,
		mediaRef: card.media
			? {
					serverId: card.media.serverId ?? null,
					ratingKey: card.media.ratingKey,
					mediaType: 'movie',
					title: card.media.title,
					mediaAvailable: card.media.mediaAvailable
				}
			: null
	}));
}
