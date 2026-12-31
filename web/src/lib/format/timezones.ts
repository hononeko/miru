import { getSupportedTimeZones, resolveBrowserTimeZone } from '$lib/wrappedHighlights';

export interface TimeZoneOption {
	/** Canonical IANA time zone identifier, or `''` when representing browser auto-detection. */
	value: string;
	/** Primary identifier shown in trigger/row (e.g. `America/New_York` or `Auto (Browser — …)`). */
	primaryLabel: string;
	/** Full combined display label including UTC offset when available (e.g. `America/New_York (UTC-4)`). */
	label: string;
	/** Normalized UTC offset string (e.g. `UTC+0`, `UTC-4`, `UTC+5:30`), or `null` when unavailable/auto. */
	offset: string | null;
	/** Lowercased multi-alias search text covering IANA ID, spaced city/region, and UTC/GMT offsets. */
	searchText: string;
	isAuto?: boolean;
}

export interface TimeZoneCatalog {
	suggested: TimeZoneOption[];
	all: TimeZoneOption[];
	flat: TimeZoneOption[];
	byValue: Map<string, TimeZoneOption>;
}

const OFFSET_CACHE_TTL_MS = 15 * 60_000;
const offsetCache = new Map<string, { value: string | null; expiresAt: number }>();

/** Returns true when `raw` is accepted by `Intl.DateTimeFormat` as a valid IANA timezone identifier. */
export function isValidIanaTimeZone(raw: string): boolean {
	const trimmed = raw.trim();
	if (!trimmed) return false;
	try {
		new Intl.DateTimeFormat(undefined, { timeZone: trimmed });
		return true;
	} catch {
		return false;
	}
}

/**
 * Formats the current UTC offset for an IANA time zone (e.g. `UTC+0`, `UTC-4`, `UTC+5:30`).
 * Results are cached briefly per timezone so filtering ~400+ zones stays instant.
 */
export function formatTimeZoneOffset(timeZone: string, atMs?: number): string | null {
	const trimmed = timeZone.trim();
	if (!trimmed) return null;

	const now = atMs ?? Date.now();
	if (atMs === undefined) {
		const cached = offsetCache.get(trimmed);
		if (cached && cached.expiresAt > now) {
			return cached.value;
		}
	}

	let formatted: string | null = null;
	try {
		const parts = new Intl.DateTimeFormat('en-US', {
			timeZone: trimmed,
			timeZoneName: 'shortOffset'
		}).formatToParts(new Date(now));
		const raw = parts.find((part) => part.type === 'timeZoneName')?.value;
		if (raw) {
			const normalized = raw.replace(/^GMT/, 'UTC');
			formatted = normalized === 'UTC' ? 'UTC+0' : normalized;
		}
	} catch {
		formatted = null;
	}

	if (atMs === undefined) {
		offsetCache.set(trimmed, { value: formatted, expiresAt: now + OFFSET_CACHE_TTL_MS });
	}
	return formatted;
}

function createIanaOption(tz: string): TimeZoneOption {
	const offset = tz === 'UTC' ? 'UTC+0' : formatTimeZoneOffset(tz);
	const label = offset ? `${tz} (${offset})` : tz;
	const spaced = tz.replace(/[/_-]+/g, ' ');
	const gmtAlias = offset ? offset.replace(/^UTC/, 'GMT') : '';
	const bareOffset = offset ? offset.replace(/^UTC/, '') : '';
	return {
		value: tz,
		primaryLabel: tz,
		label,
		offset,
		searchText: `${tz} ${spaced} ${offset ?? ''} ${gmtAlias} ${bareOffset}`.toLowerCase()
	};
}

function createAutoOption(browserTimeZone: string | null, customLabel?: string): TimeZoneOption {
	const label =
		customLabel ??
		(browserTimeZone ? `Auto (Browser — ${browserTimeZone})` : 'Auto (Browser)');
	const browserSpaced = browserTimeZone ? browserTimeZone.replace(/[/_-]+/g, ' ') : '';
	const offset = browserTimeZone ? formatTimeZoneOffset(browserTimeZone) : null;
	return {
		value: '',
		primaryLabel: label,
		label,
		offset: null,
		searchText: `auto browser local detected default ${browserTimeZone ?? ''} ${browserSpaced} ${offset ?? ''}`.toLowerCase(),
		isAuto: true
	};
}

/**
 * Builds a grouped timezone catalog with a pinned `Suggested` section (optional Auto, browser
 * timezone, UTC) and an alphabetically sorted `All timezones` section with zero duplicate values.
 */
export function buildTimeZoneCatalog(options: {
	allowAuto?: boolean;
	autoLabel?: string;
	browserTimeZone?: string | null;
	extraZones?: ReadonlyArray<string | null | undefined>;
} = {}): TimeZoneCatalog {
	const allowAuto = options.allowAuto ?? false;
	const browserTimeZone =
		options.browserTimeZone === undefined ? resolveBrowserTimeZone() : options.browserTimeZone;
	const supported = getSupportedTimeZones([browserTimeZone, ...(options.extraZones ?? [])]);

	const suggested: TimeZoneOption[] = [];
	const suggestedValues = new Set<string>();

	if (allowAuto) {
		suggested.push(createAutoOption(browserTimeZone, options.autoLabel));
		suggestedValues.add('');
	}

	if (browserTimeZone && browserTimeZone !== 'UTC' && supported.includes(browserTimeZone)) {
		suggested.push(createIanaOption(browserTimeZone));
		suggestedValues.add(browserTimeZone);
	}

	if (supported.includes('UTC') && !suggestedValues.has('UTC')) {
		suggested.push(createIanaOption('UTC'));
		suggestedValues.add('UTC');
	}

	const all: TimeZoneOption[] = [];
	for (const tz of supported) {
		if (suggestedValues.has(tz)) continue;
		all.push(createIanaOption(tz));
	}

	const flat = [...suggested, ...all];
	const byValue = new Map<string, TimeZoneOption>();
	for (const item of flat) {
		byValue.set(item.value, item);
	}

	return { suggested, all, flat, byValue };
}

/**
 * Filters timezone options with multi-token matching (e.g. `new york`, `europe berlin`, `utc+2`)
 * and ranks exact/prefix matches ahead of mid-string matches.
 */
export function filterTimeZoneOptions(
	options: ReadonlyArray<TimeZoneOption>,
	rawQuery: string
): TimeZoneOption[] {
	const normalized = rawQuery.trim().toLowerCase();
	if (!normalized) return [...options];

	const tokens = normalized.split(/\s+/).filter(Boolean);
	const scored: Array<{ option: TimeZoneOption; rank: number; order: number }> = [];

	for (let i = 0; i < options.length; i++) {
		const option = options[i];
		let matched = true;
		for (const token of tokens) {
			if (!option.searchText.includes(token)) {
				matched = false;
				break;
			}
		}
		if (!matched) continue;

		const valLower = option.value.toLowerCase();
		const labelLower = option.label.toLowerCase();
		const cityPart = valLower.includes('/') ? valLower.slice(valLower.lastIndexOf('/') + 1).replace(/_/g, ' ') : valLower;
		let rank = 3;
		if (valLower === normalized || labelLower === normalized) {
			rank = 0;
		} else if (
			valLower.startsWith(normalized) ||
			cityPart.startsWith(normalized) ||
			labelLower.startsWith(normalized)
		) {
			rank = 1;
		} else if (option.offset?.toLowerCase() === normalized) {
			rank = 2;
		}
		scored.push({ option, rank, order: i });
	}

	scored.sort((a, b) => (a.rank !== b.rank ? a.rank - b.rank : a.order - b.order));
	return scored.map((entry) => entry.option);
}
