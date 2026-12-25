import { clsx, type ClassValue } from 'clsx';
import { twMerge } from 'tailwind-merge';
import type {
	ActiveStreamDto,
	DailyPlayStatDto,
	DateFormatPreference,
	StatsGranularity,
	StatsRange,
	TimeFormatPreference
} from '$api/types';

export interface UserDateTimePrefs {
	timeFormat?: TimeFormatPreference;
	dateFormat?: DateFormatPreference;
	relativeTimestamps?: boolean;
	timeZone?: string | null;
}

export interface ZonedDateTimeParts {
	year: number;
	month: number;
	day: number;
	hour: number;
	minute: number;
	second: number;
}

const MONTH_SHORT = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];
const MONTH_NAME_TO_NUMBER: Record<string, number> = {
	jan: 1,
	january: 1,
	feb: 2,
	february: 2,
	mar: 3,
	march: 3,
	apr: 4,
	april: 4,
	may: 5,
	jun: 6,
	june: 6,
	jul: 7,
	july: 7,
	aug: 8,
	august: 8,
	sep: 9,
	sept: 9,
	september: 9,
	oct: 10,
	october: 10,
	nov: 11,
	november: 11,
	dec: 12,
	december: 12
};
const ISO_CALENDAR_DATE_RE = /^(\d{4})-(\d{2})-(\d{2})$/;
const UTC_ZONE_IDS = new Set(['utc', 'etc/utc', 'z', 'gmt', 'etc/gmt', 'etc/gmt+0', 'etc/gmt-0', 'gmt0']);

const zonedPartsFormatterCache = new Map<string, Intl.DateTimeFormat>();
const shortTzFormatterCache = new Map<string, Intl.DateTimeFormat>();

function normalizeTimeZoneId(timeZone?: string | null): string | null {
	if (typeof timeZone !== 'string') return null;
	const trimmed = timeZone.trim();
	return trimmed.length > 0 ? trimmed : null;
}

function getZonedPartsFormatter(timeZone: string): Intl.DateTimeFormat | null {
	const cached = zonedPartsFormatterCache.get(timeZone);
	if (cached) return cached;
	try {
		const formatter = new Intl.DateTimeFormat('en-US', {
			timeZone,
			year: 'numeric',
			month: '2-digit',
			day: '2-digit',
			hour: '2-digit',
			minute: '2-digit',
			second: '2-digit',
			hourCycle: 'h23'
		});
		if (typeof formatter.formatToParts !== 'function') return null;
		zonedPartsFormatterCache.set(timeZone, formatter);
		return formatter;
	} catch {
		return null;
	}
}

/**
 * Extracts calendar/clock components for `timestampMs` in the given IANA `timeZone`,
 * falling back to the browser's local timezone when `timeZone` is omitted, blank, or unsupported.
 */
export function getZonedDateTimeParts(
	timestampMs: number,
	timeZone?: string | null
): ZonedDateTimeParts {
	const tz = normalizeTimeZoneId(timeZone);
	if (tz) {
		const formatter = getZonedPartsFormatter(tz);
		if (formatter) {
			const parts = formatter.formatToParts(new Date(timestampMs));
			let year = 0;
			let month = 1;
			let day = 1;
			let hour = 0;
			let minute = 0;
			let second = 0;
			for (const p of parts) {
				if (p.type === 'year') year = Number(p.value);
				else if (p.type === 'month') month = Number(p.value);
				else if (p.type === 'day') day = Number(p.value);
				else if (p.type === 'hour') hour = Number(p.value) % 24;
				else if (p.type === 'minute') minute = Number(p.value);
				else if (p.type === 'second') second = Number(p.value);
			}
			return { year, month, day, hour, minute, second };
		}
	}
	const d = new Date(timestampMs);
	return {
		year: d.getFullYear(),
		month: d.getMonth() + 1,
		day: d.getDate(),
		hour: d.getHours(),
		minute: d.getMinutes(),
		second: d.getSeconds()
	};
}

function getShortTzFormatter(cacheKey: string, tz: string | null): Intl.DateTimeFormat | null {
	const cached = shortTzFormatterCache.get(cacheKey);
	if (cached) return cached;
	try {
		const formatter = new Intl.DateTimeFormat('en-US', {
			...(tz ? { timeZone: tz } : {}),
			timeZoneName: 'short'
		});
		if (typeof formatter.formatToParts !== 'function') return null;
		shortTzFormatterCache.set(cacheKey, formatter);
		return formatter;
	} catch {
		return null;
	}
}

/**
 * Returns a short, human-readable timezone label (e.g. `UTC`, `CET`, `EST`, `GMT+2`, `GMT+5:30`)
 * for `timeZone` (or the browser's local timezone when omitted, blank, or unsupported) at `atMs`.
 */
export function formatTimeZoneShortLabel(
	timeZone?: string | null,
	atMs = Date.now()
): string {
	const tz = normalizeTimeZoneId(timeZone);
	if (tz && UTC_ZONE_IDS.has(tz.toLowerCase())) return 'UTC';
	// If `tz` is unsupported by Intl, fall back to browser-local so the label matches `getZonedDateTimeParts`.
	const formatter =
		(tz ? getShortTzFormatter(tz, tz) : null) ?? getShortTzFormatter('__local__', null);
	if (formatter) {
		try {
			const label = formatter
				.formatToParts(new Date(atMs))
				.find((part) => part.type === 'timeZoneName')
				?.value?.trim();
			if (label) {
				if (UTC_ZONE_IDS.has(label.toLowerCase())) return 'UTC';
				return label;
			}
		} catch {
			// Fall through to Local fallback
		}
	}
	return 'Local';
}

/** Formats `timestampMs` as an ISO-8601 calendar date (`YYYY-MM-DD`) in `timeZone` (or browser local). */
export function formatIsoDateInTimeZone(
	timestampMs = Date.now(),
	timeZone?: string | null
): string {
	const parts = getZonedDateTimeParts(timestampMs, timeZone);
	return `${parts.year}-${pad2(parts.month)}-${pad2(parts.day)}`;
}

function calendarDateKey(year: number, month: number, day: number): number {
	return year * 10_000 + month * 100 + day;
}

function zonedDateKey(timestampMs: number, timeZone: string): number {
	const parts = getZonedDateTimeParts(timestampMs, timeZone);
	return calendarDateKey(parts.year, parts.month, parts.day);
}

/** Resolves the earliest UTC epoch ms whose local calendar date in `timeZone` is `>= YYYY-MM-DD`. */
function zonedMidnightMs(year: number, month: number, day: number, timeZone: string): number {
	const targetKey = calendarDateKey(year, month, day);
	const targetUtcMs = Date.UTC(year, month - 1, day, 0, 0, 0, 0);

	// Fast path: 1–2 offset steps, accepted only when verified as the exact first millisecond of targetKey.
	let guess = targetUtcMs;
	for (let i = 0; i < 2; i++) {
		const parts = getZonedDateTimeParts(guess, timeZone);
		const shownAsUtc = Date.UTC(
			parts.year,
			parts.month - 1,
			parts.day,
			parts.hour,
			parts.minute,
			parts.second
		);
		guess += targetUtcMs - shownAsUtc;
		if (
			zonedDateKey(guess, timeZone) === targetKey &&
			zonedDateKey(guess - 1, timeZone) < targetKey
		) {
			return guess;
		}
	}

	// Exact fallback for midnight DST transitions (spring-forward gaps, fall-back overlaps, skipped days):
	// binary search in 1-second steps over ±16h for the earliest instant with local date >= targetKey.
	const SEARCH_WINDOW_SEC = 16 * 3_600;
	let lo = Math.floor(targetUtcMs / 1000) - SEARCH_WINDOW_SEC;
	let hi = Math.floor(targetUtcMs / 1000) + SEARCH_WINDOW_SEC;
	while (lo < hi) {
		const mid = Math.floor((lo + hi) / 2);
		if (zonedDateKey(mid * 1000, timeZone) >= targetKey) {
			hi = mid;
		} else {
			lo = mid + 1;
		}
	}
	return lo * 1000;
}

/**
 * Parses an ISO-8601 calendar date (`YYYY-MM-DD`) into inclusive `[startOfDayMs, endOfDayMs]` UTC bounds
 * in `timeZone` (or browser local time when `timeZone` is omitted/blank).
 */
export function zonedDateBoundsMs(
	dateStr: string,
	timeZone?: string | null
): { startOfDayMs: number; endOfDayMs: number } | null {
	const parsed = parseIsoCalendarDate(dateStr);
	if (!parsed) return null;
	const year = Number(parsed.year);
	const month = parsed.month;
	const day = parsed.day;
	// Verify calendar validity (rejects e.g. 2026-02-30)
	const utcCheck = new Date(Date.UTC(year, month - 1, day));
	if (
		utcCheck.getUTCFullYear() !== year ||
		utcCheck.getUTCMonth() !== month - 1 ||
		utcCheck.getUTCDate() !== day
	) {
		return null;
	}
	const tz = normalizeTimeZoneId(timeZone);
	if (!tz || !getZonedPartsFormatter(tz)) {
		const startOfDayMs = new Date(year, month - 1, day, 0, 0, 0, 0).getTime();
		const nextDayStartMs = new Date(year, month - 1, day + 1, 0, 0, 0, 0).getTime();
		if (nextDayStartMs <= startOfDayMs) return null;
		return { startOfDayMs, endOfDayMs: nextDayStartMs - 1 };
	}
	const startOfDayMs = zonedMidnightMs(year, month, day, tz);
	const nextUtc = new Date(Date.UTC(year, month - 1, day + 1));
	const nextDayStartMs = zonedMidnightMs(
		nextUtc.getUTCFullYear(),
		nextUtc.getUTCMonth() + 1,
		nextUtc.getUTCDate(),
		tz
	);
	if (nextDayStartMs <= startOfDayMs) return null;
	return { startOfDayMs, endOfDayMs: nextDayStartMs - 1 };
}

export function zonedDateRangeBoundsMs(
	startIsoDate: string,
	endIsoDate?: string | null,
	timeZone?: string | null
): { fromMs: number; toMs: number } | null {
	const start = zonedDateBoundsMs(startIsoDate, timeZone);
	if (!start) return null;
	const end = endIsoDate ? zonedDateBoundsMs(endIsoDate, timeZone) : start;
	if (!end || end.endOfDayMs < start.startOfDayMs) return null;
	return { fromMs: start.startOfDayMs, toMs: end.endOfDayMs };
}

/** Formats an hour of day (0–23) as `HH:00` (24h) or `12:00 AM` (12h). */
export function formatHourOfDay(hour: number, timeFormat: TimeFormatPreference = '24h'): string {
	const safe = ((Math.floor(hour) % 24) + 24) % 24;
	if (timeFormat === '12h') {
		const period = safe >= 12 ? 'PM' : 'AM';
		const hour12 = safe % 12 === 0 ? 12 : safe % 12;
		return `${hour12}:00 ${period}`;
	}
	return `${pad2(safe)}:00`;
}

/** Formats an inclusive hour range (e.g. `00:00–00:59` or `12:00–12:59 AM`, `00:00–03:59` or `12:00 AM–3:59 AM`). */
export function formatHourRange(
	startHour: number,
	endHour: number,
	timeFormat: TimeFormatPreference = '24h'
): string {
	const s = ((Math.floor(startHour) % 24) + 24) % 24;
	const e = ((Math.floor(endHour) % 24) + 24) % 24;
	if (timeFormat === '12h') {
		const sPeriod = s >= 12 ? 'PM' : 'AM';
		const ePeriod = e >= 12 ? 'PM' : 'AM';
		const s12 = s % 12 === 0 ? 12 : s % 12;
		const e12 = e % 12 === 0 ? 12 : e % 12;
		if (sPeriod === ePeriod) {
			return `${s12}:00–${e12}:59 ${ePeriod}`;
		}
		return `${s12}:00 ${sPeriod}–${e12}:59 ${ePeriod}`;
	}
	return `${pad2(s)}:00–${pad2(e)}:59`;
}

function pad2(n: number): string {
	return String(n).padStart(2, '0');
}

function parseIsoCalendarDate(isoDate: string): { year: string; month: number; day: number } | null {
	const match = ISO_CALENDAR_DATE_RE.exec(isoDate.trim());
	if (!match) return null;
	const month = Number(match[2]);
	const day = Number(match[3]);
	if (month < 1 || month > 12 || day < 1 || day > 31) return null;
	return { year: match[1], month, day };
}

export function formatCalendarDate(isoDate: string, dateFormat: DateFormatPreference = 'iso'): string {
	const parsed = parseIsoCalendarDate(isoDate);
	if (!parsed) return isoDate;
	if (dateFormat === 'mdy') {
		return `${MONTH_SHORT[parsed.month - 1]} ${parsed.day}, ${parsed.year}`;
	}
	if (dateFormat === 'dmy') {
		return `${pad2(parsed.day)}/${pad2(parsed.month)}/${parsed.year}`;
	}
	return `${parsed.year}-${pad2(parsed.month)}-${pad2(parsed.day)}`;
}

/** Input placeholder matching the user's preferred calendar date layout. */
export function dateFormatPlaceholder(dateFormat: DateFormatPreference = 'iso'): string {
	if (dateFormat === 'mdy') return 'MMM D, YYYY';
	if (dateFormat === 'dmy') return 'DD/MM/YYYY';
	return 'YYYY-MM-DD';
}

function toValidIsoCalendarDate(year: number, month: number, day: number): string | null {
	if (!Number.isInteger(year) || year < 1 || year > 9999) return null;
	if (!Number.isInteger(month) || month < 1 || month > 12) return null;
	if (!Number.isInteger(day) || day < 1 || day > 31) return null;
	const check = new Date(Date.UTC(year, month - 1, day));
	if (
		check.getUTCFullYear() !== year ||
		check.getUTCMonth() !== month - 1 ||
		check.getUTCDate() !== day
	) {
		return null;
	}
	return `${String(year).padStart(4, '0')}-${pad2(month)}-${pad2(day)}`;
}

/**
 * Parses a user-entered calendar date string in the preferred `dateFormat` (plus unambiguous ISO
 * `YYYY-MM-DD` fallback) into a validated `YYYY-MM-DD` string, or `null` if incomplete/invalid.
 * When `strict` is true (e.g. during live `input` events), requires full canonical formatting so
 * partial edits do not prematurely commit.
 */
export function parseCalendarDateInput(
	input: string,
	dateFormat: DateFormatPreference = 'iso',
	options?: { strict?: boolean }
): string | null {
	const trimmed = input.trim();
	if (!trimmed) return null;

	const isoMatch = ISO_CALENDAR_DATE_RE.exec(trimmed);
	if (isoMatch) {
		return toValidIsoCalendarDate(Number(isoMatch[1]), Number(isoMatch[2]), Number(isoMatch[3]));
	}

	const strict = options?.strict ?? false;

	if (dateFormat === 'dmy') {
		const m = (strict ? /^(\d{2})\/(\d{2})\/(\d{4})$/ : /^(\d{1,2})[\/.-](\d{1,2})[\/.-](\d{4})$/).exec(
			trimmed
		);
		if (!m) return null;
		return toValidIsoCalendarDate(Number(m[3]), Number(m[2]), Number(m[1]));
	}

	if (dateFormat === 'mdy') {
		const named = (
			strict
				? /^([a-zA-Z]{3,9})\s+(\d{1,2}),\s*(\d{4})$/
				: /^([a-zA-Z]{3,9})\.?\s+(\d{1,2})(?:,\s*|\s+)(\d{4})$/
		).exec(trimmed);
		if (named) {
			const month = MONTH_NAME_TO_NUMBER[named[1].toLowerCase()];
			if (!month) return null;
			return toValidIsoCalendarDate(Number(named[3]), month, Number(named[2]));
		}
		const numeric = (
			strict ? /^(\d{2})\/(\d{2})\/(\d{4})$/ : /^(\d{1,2})[\/.-](\d{1,2})[\/.-](\d{4})$/
		).exec(trimmed);
		if (!numeric) return null;
		return toValidIsoCalendarDate(Number(numeric[3]), Number(numeric[1]), Number(numeric[2]));
	}

	if (!strict) {
		const looseIso = /^(\d{4})[\/.-](\d{1,2})[\/.-](\d{1,2})$/.exec(trimmed);
		if (looseIso) {
			return toValidIsoCalendarDate(Number(looseIso[1]), Number(looseIso[2]), Number(looseIso[3]));
		}
	}

	return null;
}

/** The month and day of an ISO date, in the order of the preferred date layout. */
export function formatCalendarMonthDay(isoDate: string, dateFormat: DateFormatPreference = 'iso'): string {
	const parsed = parseIsoCalendarDate(isoDate);
	if (!parsed) return isoDate;
	if (dateFormat === 'mdy') return `${MONTH_SHORT[parsed.month - 1]} ${parsed.day}`;
	if (dateFormat === 'dmy') return `${pad2(parsed.day)}/${pad2(parsed.month)}`;
	return `${pad2(parsed.month)}-${pad2(parsed.day)}`;
}

export function getCalendarDateAxisParts(
	isoDate: string,
	prevIsoDate?: string | null
): { dayLabel: string; monthLabel?: string } {
	const parsed = parseIsoCalendarDate(isoDate);
	if (!parsed) {
		return { dayLabel: isoDate.slice(8, 10) || isoDate };
	}
	const dayLabel = pad2(parsed.day);
	const monthShort = MONTH_SHORT[parsed.month - 1];
	const prev = prevIsoDate ? parseIsoCalendarDate(prevIsoDate) : null;
	if (!prev) {
		return { dayLabel, monthLabel: monthShort };
	}
	if (parsed.year !== prev.year) {
		return { dayLabel, monthLabel: `${monthShort} '${parsed.year.slice(2)}` };
	}
	if (parsed.month !== prev.month) {
		return { dayLabel, monthLabel: monthShort };
	}
	return { dayLabel };
}

export function getActivityBucketAxisParts(
	isoDate: string,
	prevIsoDate?: string | null,
	granularity: StatsGranularity = 'day'
): { dayLabel: string; monthLabel?: string } {
	if (granularity !== 'month') {
		return getCalendarDateAxisParts(isoDate, prevIsoDate);
	}
	const parsed = parseIsoCalendarDate(isoDate);
	if (!parsed) {
		return { dayLabel: isoDate };
	}
	const monthShort = MONTH_SHORT[parsed.month - 1];
	const prev = prevIsoDate ? parseIsoCalendarDate(prevIsoDate) : null;
	if (!prev || parsed.year !== prev.year) {
		return { dayLabel: monthShort, monthLabel: parsed.year };
	}
	return { dayLabel: monthShort };
}

export function formatActivityBucketHeading(
	bucket: Pick<DailyPlayStatDto, 'date' | 'endDate'>,
	granularity: StatsGranularity = 'day',
	dateFormat: DateFormatPreference = 'iso'
): string {
	if (granularity === 'month') {
		const parsed = parseIsoCalendarDate(bucket.date);
		if (parsed) {
			return `${MONTH_SHORT[parsed.month - 1]} ${parsed.year}`;
		}
	}
	if (granularity === 'week' && bucket.endDate) {
		if (dateFormat === 'iso') {
			return `${formatCalendarDate(bucket.date, dateFormat)} – ${formatCalendarDate(bucket.endDate, dateFormat)}`;
		}
		return `${formatCalendarMonthDay(bucket.date, dateFormat)} – ${formatCalendarDate(bucket.endDate, dateFormat)}`;
	}
	return formatCalendarDate(bucket.date, dateFormat);
}

export function formatActivityBucketShort(
	bucket: Pick<DailyPlayStatDto, 'date' | 'endDate'>,
	granularity: StatsGranularity = 'day',
	dateFormat: DateFormatPreference = 'iso'
): string {
	if (granularity === 'month') {
		const parsed = parseIsoCalendarDate(bucket.date);
		if (parsed) {
			return `${MONTH_SHORT[parsed.month - 1]} ${parsed.year}`;
		}
	}
	if (granularity === 'week' && bucket.endDate) {
		return `${formatCalendarMonthDay(bucket.date, dateFormat)}–${formatCalendarMonthDay(bucket.endDate, dateFormat)}`;
	}
	return formatCalendarMonthDay(bucket.date, dateFormat);
}

function formatDateFromParts(
	parts: ZonedDateTimeParts,
	dateFormat: DateFormatPreference = 'iso'
): string {
	const { year, month, day } = parts;
	if (dateFormat === 'mdy') {
		return `${MONTH_SHORT[month - 1]} ${day}, ${year}`;
	}
	if (dateFormat === 'dmy') {
		return `${pad2(day)}/${pad2(month)}/${year}`;
	}
	return `${year}-${pad2(month)}-${pad2(day)}`;
}

function formatTimeFromParts(
	parts: ZonedDateTimeParts,
	timeFormat: TimeFormatPreference = '24h'
): string {
	const { hour, minute } = parts;
	const minutes = pad2(minute);
	if (timeFormat === '12h') {
		const period = hour >= 12 ? 'PM' : 'AM';
		const hour12 = hour % 12 === 0 ? 12 : hour % 12;
		return `${hour12}:${minutes} ${period}`;
	}
	return `${pad2(hour)}:${minutes}`;
}

function formatDatePart(
	timestampMs: number,
	dateFormat: DateFormatPreference = 'iso',
	timeZone?: string | null
): string {
	return formatDateFromParts(getZonedDateTimeParts(timestampMs, timeZone), dateFormat);
}

export function cn(...inputs: ClassValue[]): string {
	return twMerge(clsx(inputs));
}

export function safeHttpUrl(raw: string | null | undefined): string | null {
	const trimmed = raw?.trim();
	if (!trimmed) return null;
	let parsed: URL;
	try {
		parsed = new URL(trimmed);
	} catch {
		return null;
	}
	if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') return null;
	if (!parsed.host || parsed.username || parsed.password) return null;
	return parsed.toString();
}

export function streamKey(stream: Pick<ActiveStreamDto, 'serverId' | 'sessionKey'> & { media: { ratingKey: string } }): string {
	return `${stream.serverId}:${stream.sessionKey}:${stream.media.ratingKey}`;
}

export function formatDurationSec(totalSeconds: number | null | undefined): string {
	if (!totalSeconds || totalSeconds <= 0) return '0m';
	const sec = Math.floor(totalSeconds);
	const hours = Math.floor(sec / 3600);
	const minutes = Math.floor((sec % 3600) / 60);
	const seconds = sec % 60;
	if (hours > 0) return `${hours}h ${minutes}m`;
	if (minutes > 0) return seconds > 0 ? `${minutes}m ${seconds}s` : `${minutes}m`;
	return `${seconds}s`;
}

/**
 * Formats long library-scale durations using days & hours once past 48h (e.g. "98d 5h" instead of "2357h 20m"),
 * falling back to formatDurationSec for shorter durations.
 */
export function formatCatalogDuration(totalSeconds: number | null | undefined): string {
	if (!totalSeconds || totalSeconds <= 0) return '0m';
	const sec = Math.floor(totalSeconds);
	if (sec < 48 * 3600) return formatDurationSec(sec);
	const days = Math.floor(sec / 86_400);
	const hours = Math.floor((sec % 86_400) / 3600);
	return hours > 0 ? `${days.toLocaleString('en-US')}d ${hours}h` : `${days.toLocaleString('en-US')}d`;
}

export function formatClockMs(ms: number | null | undefined): string {
	if (!ms || ms <= 0) return '0:00';
	const totalSec = Math.floor(ms / 1000);
	const h = Math.floor(totalSec / 3600);
	const m = Math.floor((totalSec % 3600) / 60);
	const s = totalSec % 60;
	const pad = (n: number) => String(n).padStart(2, '0');
	return h > 0 ? `${h}:${pad(m)}:${pad(s)}` : `${m}:${pad(s)}`;
}

export function formatBytes(bytes: number | null | undefined): string {
	if (!bytes || bytes <= 0) return '0 B';
	const units = ['B', 'KB', 'MB', 'GB', 'TB', 'PB'];
	let idx = 0;
	let value = bytes;
	while (value >= 1024 && idx < units.length - 1) {
		value /= 1024;
		idx++;
	}
	return `${value >= 100 ? value.toFixed(0) : value.toFixed(1)} ${units[idx]}`;
}

/**
 * A statistic's percentage as a label, e.g. a share of plays or an average completion. A value above zero but
 * under 1% reads "<1%", since a figure like 0.1% only suggests precision the stat does not have.
 */
export function formatStatPercent(value: number | null | undefined, decimals = 1): string {
	if (value == null || !Number.isFinite(value) || value <= 0) return `${(0).toFixed(decimals)}%`;
	if (value < 1) return '<1%';
	return `${value.toFixed(decimals)}%`;
}

/** Width of a bar showing a percentage, proportional to it and clamped to 0–100%. */
export function statBarWidth(value: number | null | undefined): string {
	if (value == null || !Number.isFinite(value) || value <= 0) return '0%';
	return `${Math.min(value, 100)}%`;
}

/** GPU-composited scaleX transform value for single-track linear bars inside an overflow-hidden track. */
export function statBarScale(value: number | null | undefined): string {
	if (value == null || !Number.isFinite(value) || value <= 0) return 'scaleX(0)';
	const ratio = Math.min(value, 100) / 100;
	const clamped = Number(Math.max(0.012, ratio).toFixed(4));
	return `scaleX(${clamped})`;
}

export function formatBandwidthKbps(kbps: number | null | undefined): string {
	if (!kbps || kbps <= 0) return '0 Mbps';
	if (kbps >= 1000) return `${(kbps / 1000).toFixed(1)} Mbps`;
	return `${Math.round(kbps)} kbps`;
}

export function formatDateTime(
	timestampMs: number | null | undefined,
	prefs?: UserDateTimePrefs
): string {
	if (!timestampMs) return '—';
	const parts = getZonedDateTimeParts(timestampMs, prefs?.timeZone);
	return `${formatDateFromParts(parts, prefs?.dateFormat)} ${formatTimeFromParts(parts, prefs?.timeFormat)}`;
}

/**
 * Formats a playback start–stop time window (e.g. `21:09–21:41`, or `21:09` for point-in-time
 * sparse imports or sub-minute plays where start and stop format to the same minute). Includes
 * dates when the interval crosses midnight or falls on a different calendar day than
 * `referenceDayMs`.
 */
export function formatTimeRange(
	startedAtMs: number | null | undefined,
	stoppedAtMs: number | null | undefined,
	prefs?: UserDateTimePrefs,
	referenceDayMs?: number | null
): string {
	const hasStart = typeof startedAtMs === 'number' && Number.isFinite(startedAtMs) && startedAtMs > 0;
	const hasStop = typeof stoppedAtMs === 'number' && Number.isFinite(stoppedAtMs) && stoppedAtMs > 0;
	if (!hasStart && !hasStop) return '—';
	const startMs = hasStart ? startedAtMs : (stoppedAtMs as number);
	const stopMs = hasStop ? stoppedAtMs : (startedAtMs as number);
	const lo = Math.min(startMs, stopMs);
	const hi = Math.max(startMs, stopMs);

	const startParts = getZonedDateTimeParts(lo, prefs?.timeZone);
	const stopParts = getZonedDateTimeParts(hi, prefs?.timeZone);
	const startDateKey = `${startParts.year}-${startParts.month}-${startParts.day}`;
	const stopDateKey = `${stopParts.year}-${stopParts.month}-${stopParts.day}`;
	const refParts =
		typeof referenceDayMs === 'number' && Number.isFinite(referenceDayMs) && referenceDayMs > 0
			? getZonedDateTimeParts(referenceDayMs, prefs?.timeZone)
			: null;
	const refDateKey = refParts ? `${refParts.year}-${refParts.month}-${refParts.day}` : null;

	const startTime = formatTimeFromParts(startParts, prefs?.timeFormat);
	const stopTime = formatTimeFromParts(stopParts, prefs?.timeFormat);
	const sameCalendarDay = startDateKey === stopDateKey;

	if (lo === hi || (sameCalendarDay && startTime === stopTime)) {
		if (refDateKey && startDateKey !== refDateKey) {
			return `${formatDateFromParts(startParts, prefs?.dateFormat)} ${startTime}`;
		}
		return startTime;
	}

	if (sameCalendarDay) {
		if (refDateKey && startDateKey !== refDateKey) {
			return `${formatDateFromParts(startParts, prefs?.dateFormat)} ${startTime}–${stopTime}`;
		}
		return `${startTime}–${stopTime}`;
	}

	return `${formatDateFromParts(startParts, prefs?.dateFormat)} ${startTime} – ${formatDateFromParts(stopParts, prefs?.dateFormat)} ${stopTime}`;
}

/**
 * Full date+time tooltip label for a playback window (single timestamp when start and stop match).
 */
export function formatTimeRangeFull(
	startedAtMs: number | null | undefined,
	stoppedAtMs: number | null | undefined,
	prefs?: UserDateTimePrefs
): string {
	const hasStart = typeof startedAtMs === 'number' && Number.isFinite(startedAtMs) && startedAtMs > 0;
	const hasStop = typeof stoppedAtMs === 'number' && Number.isFinite(stoppedAtMs) && stoppedAtMs > 0;
	if (!hasStart && !hasStop) return '—';
	const startMs = hasStart ? startedAtMs : (stoppedAtMs as number);
	const stopMs = hasStop ? stoppedAtMs : (startedAtMs as number);
	const lo = Math.min(startMs, stopMs);
	const hi = Math.max(startMs, stopMs);
	const startFormatted = formatDateTime(lo, prefs);
	const stopFormatted = formatDateTime(hi, prefs);
	return startFormatted === stopFormatted ? startFormatted : `${startFormatted} – ${stopFormatted}`;
}

export function formatRelativeTime(
	timestampMs: number | null | undefined,
	nowMsOrPrefs: number | UserDateTimePrefs = Date.now(),
	maybePrefs?: UserDateTimePrefs
): string {
	if (!timestampMs) return 'Never';
	const nowMs = typeof nowMsOrPrefs === 'number' ? nowMsOrPrefs : Date.now();
	const prefs = typeof nowMsOrPrefs === 'object' ? nowMsOrPrefs : maybePrefs;
	if (prefs?.relativeTimestamps === false) {
		return formatDateTime(timestampMs, prefs);
	}
	const diffSec = Math.max(0, Math.floor((nowMs - timestampMs) / 1000));
	if (diffSec < 60) return `${diffSec}s ago`;
	const diffMin = Math.floor(diffSec / 60);
	if (diffMin < 60) return `${diffMin}m ago`;
	const diffHr = Math.floor(diffMin / 60);
	if (diffHr < 24) return `${diffHr}h ago`;
	const diffDays = Math.floor(diffHr / 24);
	if (diffDays < 30) return `${diffDays}d ago`;
	return formatDatePart(timestampMs, prefs?.dateFormat, prefs?.timeZone);
}

const MINUTE_MS = 60_000;
const DAY_MS = 86_400_000;

/**
 * When something happened, the one way Miru shows it (DESIGN.md: Timestamp). Within the last day, and with relative
 * timestamps on, it says how long ago ("just now", "12m ago", "3h ago"); otherwise the date and the time, in the
 * user's formats. Anything older than a day always shows its time.
 */
export function formatTimestamp(
	timestampMs: number | null | undefined,
	prefs?: UserDateTimePrefs,
	nowMs = Date.now()
): string {
	if (typeof timestampMs !== 'number' || !Number.isFinite(timestampMs) || timestampMs === 0) return '—';
	const ageMs = nowMs - timestampMs;
	// Tolerate small server-ahead clock skew (< 60s) so fresh events say "just now" instead of flickering.
	if (prefs?.relativeTimestamps !== false && ageMs > -MINUTE_MS && ageMs < DAY_MS) {
		if (ageMs < MINUTE_MS) return 'just now';
		const minutes = Math.floor(ageMs / MINUTE_MS);
		return minutes < 60 ? `${minutes}m ago` : `${Math.floor(minutes / 60)}h ago`;
	}
	return formatDateTime(timestampMs, prefs);
}

export function formatPreferencePreview(prefs: UserDateTimePrefs, sampleMs = Date.now()): string {
	const absolute = formatDateTime(sampleMs, prefs);
	if (prefs.relativeTimestamps !== false) {
		return `${absolute} · ${formatTimestamp(sampleMs, prefs, sampleMs + 5 * 60_000)}`;
	}
	return absolute;
}

export function formatFullUtc(timestampMs: number | null | undefined): string {
	if (!timestampMs) return '—';
	return new Date(timestampMs).toISOString().replace('T', ' ').slice(0, 19) + ' UTC';
}

export interface DecisionMetaContext {
	videoDecision?: string | null;
	audioDecision?: string | null;
	mediaType?: string | null;
}

export type EffectiveDecisionKind =
	| 'direct_play'
	| 'direct_stream'
	| 'audio_transcode'
	| 'hw_transcode'
	| 'sw_transcode';

export interface DecisionBadgeMeta {
	label: string;
	shortLabel: string;
	tone: 'direct-play' | 'direct-stream' | 'hw-transcode' | 'sw-transcode';
	kind: EffectiveDecisionKind;
}

const DIRECT_STREAM_TRACK_DECISIONS = new Set([
	'direct_play',
	'directplay',
	'direct_stream',
	'directstream',
	'copy'
]);

export function getDecisionMeta(
	decision: string | null | undefined,
	hwTranscode = false,
	context?: DecisionMetaContext
): DecisionBadgeMeta {
	const norm = (decision ?? '').trim().toLowerCase();
	if (norm === 'direct_play' || norm === 'directplay') {
		return { label: 'Direct Play', shortLabel: 'Direct Play', tone: 'direct-play', kind: 'direct_play' };
	}
	if (norm === 'direct_stream' || norm === 'directstream' || norm === 'copy') {
		return { label: 'Direct Stream', shortLabel: 'Direct Stream', tone: 'direct-stream', kind: 'direct_stream' };
	}
	if (norm === 'audio_transcode' || norm === 'audiotranscode') {
		return { label: 'Audio Transcode', shortLabel: 'Audio Transcode', tone: 'direct-stream', kind: 'audio_transcode' };
	}

	const normVideo = (context?.videoDecision ?? '').trim().toLowerCase() || null;
	const normAudio = (context?.audioDecision ?? '').trim().toLowerCase() || null;
	const mediaType = (context?.mediaType ?? '').trim().toLowerCase() || null;
	const isTrack = mediaType === 'track';

	if (normAudio === 'transcode') {
		if (normVideo !== null && DIRECT_STREAM_TRACK_DECISIONS.has(normVideo)) {
			return {
				label: 'Direct Stream',
				shortLabel: 'Direct Stream',
				tone: 'direct-stream',
				kind: 'direct_stream'
			};
		}
		if (normVideo === null) {
			if (isTrack || mediaType === null) {
				return {
					label: 'Audio Transcode',
					shortLabel: 'Audio Transcode',
					tone: 'direct-stream',
					kind: 'audio_transcode'
				};
			}
			return {
				label: 'Direct Stream',
				shortLabel: 'Direct Stream',
				tone: 'direct-stream',
				kind: 'direct_stream'
			};
		}
	}

	if (isTrack && normVideo !== 'transcode') {
		return {
			label: 'Audio Transcode',
			shortLabel: 'Audio Transcode',
			tone: 'direct-stream',
			kind: 'audio_transcode'
		};
	}

	if (hwTranscode) {
		return { label: 'HW Transcode', shortLabel: 'HW Transcode', tone: 'hw-transcode', kind: 'hw_transcode' };
	}
	return { label: 'SW Transcode', shortLabel: 'SW Transcode', tone: 'sw-transcode', kind: 'sw_transcode' };
}

export type StreamSortMode = 'attention' | 'started';

type SortableStream = {
	state: string;
	startedAtMs: number;
	media: { mediaType: string };
	technical: {
		streamDecision: string;
		videoDecision?: string | null;
		audioDecision?: string | null;
		hwTranscode: boolean;
		throttled: boolean;
		transcodeSpeed?: number | null;
	};
};

/**
 * Ranks an active stream by operational urgency for live triage:
 * 0 = buffering, 1 = lagging (<1.0x) transcode, 2 = playing (including healthy transcodes), 3 = paused.
 */
export function streamAttentionRank(stream: SortableStream): number {
	const state = (stream.state || 'playing').toLowerCase();
	if (state === 'buffering') return 0;
	if (state === 'paused') return 3;
	if (!stream.technical.throttled && stream.technical.transcodeSpeed != null && stream.technical.transcodeSpeed < 1) {
		return 1;
	}
	return 2;
}

/** Sorts active streams either by triage urgency (`attention`) or start time (`started`), preserving chronological or resumed tie-break order. */
export function sortActiveStreams<T extends SortableStream>(
	streams: ReadonlyArray<T>,
	mode: StreamSortMode = 'attention',
	tieBreakOrder?: ReadonlyMap<string, number>,
	keyOf?: (stream: T) => string
): T[] {
	if (mode === 'started') {
		return [...streams].sort((a, b) => a.startedAtMs - b.startedAtMs);
	}
	return [...streams].sort((a, b) => {
		const diff = streamAttentionRank(a) - streamAttentionRank(b);
		if (diff !== 0) return diff;
		const aOrder = (tieBreakOrder && keyOf ? tieBreakOrder.get(keyOf(a)) : undefined) ?? a.startedAtMs;
		const bOrder = (tieBreakOrder && keyOf ? tieBreakOrder.get(keyOf(b)) : undefined) ?? b.startedAtMs;
		return aOrder !== bOrder ? aOrder - bOrder : a.startedAtMs - b.startedAtMs;
	});
}

/**
 * Formats a stream or track delivery decision using Miru's unified vocabulary without leaking raw enum values.
 * When `hwTranscode` is omitted or null, `transcode` renders as "Transcode".
 */
export function formatStreamDecision(
	decision: string | null | undefined,
	hwTranscode?: boolean | null
): string | null {
	const norm = (decision ?? '').trim().toLowerCase();
	if (!norm) return null;
	if (norm === 'direct_play' || norm === 'directplay') return 'Direct Play';
	if (norm === 'direct_stream' || norm === 'directstream' || norm === 'copy') return 'Direct Stream';
	if (norm === 'transcode') {
		if (hwTranscode === true) return 'HW Transcode';
		if (hwTranscode === false) return 'SW Transcode';
		return 'Transcode';
	}
	if (norm === 'burn') return 'Burn-in';
	if (norm === 'ignore' || norm === 'none') return 'None';
	return norm
		.split(/[\s_-]+/)
		.filter(Boolean)
		.map((part) => part.charAt(0).toUpperCase() + part.slice(1))
		.join(' ');
}

/** Formats a codec or container flow such as `HEVC → H264`, or returns the source codec when unchanged. */
export function formatCodecFlow(
	source: string | null | undefined,
	target: string | null | undefined
): string | null {
	const src = source?.trim().toUpperCase() || null;
	const dst = target?.trim().toUpperCase() || null;
	if (src && dst && src !== dst) return `${src} → ${dst}`;
	if (dst && !src) return `→ ${dst}`;
	return src;
}

/** Human-readable labels for canonical transcode root-cause codes. */
export const TRANSCODE_CAUSE_LABELS: Record<string, string> = {
	subtitle_burn_in: 'Subtitle Burn-in',
	hdr_tone_mapping: 'HDR Tone-Mapping',
	resolution_or_bitrate: 'Resolution / Bitrate Cap',
	video_codec: 'Incompatible Video Codec',
	audio_channels: 'Audio Channel Downmix',
	audio_codec: 'Audio Codec Transcode',
	subtitle_transcode: 'Subtitle Conversion',
	container_remux: 'Container Remux',
	other: 'Other / Unspecified'
};

export function formatTranscodeCauseLabel(code: string | null | undefined): string {
	const key = code?.trim().toLowerCase();
	if (!key) return '';
	return TRANSCODE_CAUSE_LABELS[key] ?? key.replace(/_/g, ' ');
}

export function formatAudioChannels(channels: number | null | undefined): string | null {
	if (channels == null || channels <= 0) return null;
	if (channels === 1) return '1.0';
	if (channels === 2) return '2.0';
	if (channels === 6) return '5.1';
	if (channels === 8) return '7.1';
	return `${channels}ch`;
}

export function formatResolutionLabel(raw: string | null | undefined): string | null {
	const cleaned = raw?.trim().toLowerCase();
	if (!cleaned) return null;
	if (cleaned === '8k' || cleaned === '4320p' || cleaned === '4320') return '8K';
	if (cleaned === '4k' || cleaned === '2160p' || cleaned === '2160' || cleaned === 'uhd') return '4K';
	if (cleaned === 'sd') return 'SD';
	const numeric = Number.parseInt(cleaned.replace(/[pi]$/, ''), 10);
	if (Number.isFinite(numeric) && numeric > 0 && /^\d+[pi]?$/.test(cleaned)) {
		return `${numeric}P`;
	}
	return raw!.trim().toUpperCase();
}

export function formatResolutionFlow(
	source: string | null | undefined,
	target: string | null | undefined
): string | null {
	const src = formatResolutionLabel(source);
	const dst = formatResolutionLabel(target);
	if (src && dst && src !== dst) return `${src} → ${dst}`;
	if (dst && !src) return `→ ${dst}`;
	return src;
}

/** Formats a live player name + platform without duplicating identical or already-contained platform names (e.g. `Chrome · Chrome` -> `Chrome`). */
export function formatLivePlayerLabel(player: {
	name?: string | null;
	product?: string | null;
	platform?: string | null;
}): string {
	const name = (player.name || player.product || '').trim();
	const platform = (player.platform || '').trim();
	if (!name) return platform;
	if (!platform) return name;
	if (
		name.toLowerCase() === platform.toLowerCase() ||
		name.toLowerCase().includes(platform.toLowerCase())
	) {
		return name;
	}
	return `${name} · ${platform}`;
}

/**
 * Removes a redundant leading viewer label from a formatted player string (for example when
 * anonymous IPTV servers derive both the synthetic viewer name and player label from the client
 * app: `"TiviMate"` + `"TiviMate (192.168.1.42) · Android TV"` -> `"192.168.1.42 · Android TV"`).
 */
export function formatViewerPlayerSuffix(
	displayUser: string | null | undefined,
	playerLabel: string | null | undefined
): string | null {
	const raw = playerLabel?.trim();
	if (!raw) return null;
	const normUser = displayUser?.trim().toLowerCase();
	if (!normUser) return raw;
	const normPlayer = raw.toLowerCase();
	if (normPlayer === normUser) return null;

	const dotPrefix = `${normUser} · `;
	if (normPlayer.startsWith(dotPrefix)) {
		const stripped = raw.slice(dotPrefix.length).trim();
		return stripped.length > 0 ? stripped : null;
	}

	const parenPrefix = `${normUser} (`;
	if (normPlayer.startsWith(parenPrefix)) {
		const rest = raw.slice(normUser.length).trim();
		const closeIdx = rest.indexOf(')');
		if (rest.startsWith('(') && closeIdx > 1) {
			const inner = rest.slice(1, closeIdx).trim();
			const after = rest.slice(closeIdx + 1).trim();
			const cleanedAfter = after.replace(/^·\s*/, '').trim();
			const parts = [inner, cleanedAfter].filter(Boolean);
			return parts.length > 0 ? parts.join(' · ') : null;
		}
	}

	return raw;
}

export function formatAudioChannelFlow(
	source: number | null | undefined,
	target: number | null | undefined
): string | null {
	const src = formatAudioChannels(source);
	const dst = formatAudioChannels(target);
	if (src && dst && src !== dst) return `${src} → ${dst}`;
	if (dst && !src) return `→ ${dst}`;
	return src;
}

/** Formats a subtitle delivery decision (and optional codec, e.g. `Burn-in (PGS)`) for technical play detail views. */
export function formatSubtitleDecision(
	decision: string | null | undefined,
	codec?: string | null | undefined
): string | null {
	const raw = decision?.trim().toLowerCase();
	const codecLabel = codec?.trim().toUpperCase() || null;
	if (!raw || raw === 'none' || raw === 'ignore') return codecLabel;
	let decisionLabel: string;
	if (raw === 'burn') decisionLabel = 'Burn-in';
	else if (raw === 'transcode') decisionLabel = 'Transcode';
	else if (raw === 'copy') decisionLabel = 'Copy';
	else decisionLabel = raw.charAt(0).toUpperCase() + raw.slice(1);
	return codecLabel ? `${decisionLabel} (${codecLabel})` : decisionLabel;
}

export interface StreamTechSummaryInput {
	videoResolution?: string | null;
	transcodeVideoResolution?: string | null;
	videoCodec?: string | null;
	transcodeVideoCodec?: string | null;
	videoDecision?: string | null;
	audioCodec?: string | null;
	transcodeAudioCodec?: string | null;
	audioChannels?: number | null;
	transcodeAudioChannels?: number | null;
	audioDecision?: string | null;
}

/** Builds a compact video stream summary (e.g. `4K → 1080p · HEVC → H264 · Transcode`). */
export function formatVideoStreamSummary(streamTech: StreamTechSummaryInput): string {
	return (
		[
			formatResolutionFlow(streamTech.videoResolution, streamTech.transcodeVideoResolution),
			formatCodecFlow(streamTech.videoCodec, streamTech.transcodeVideoCodec),
			formatStreamDecision(streamTech.videoDecision)
		]
			.filter(Boolean)
			.join(' · ') || '—'
	);
}

/** Builds a compact audio stream summary (e.g. `TRUEHD → AAC · 7.1 → 2.0 · Transcode`). */
export function formatAudioStreamSummary(streamTech: StreamTechSummaryInput): string {
	return (
		[
			formatCodecFlow(streamTech.audioCodec, streamTech.transcodeAudioCodec),
			formatAudioChannelFlow(streamTech.audioChannels, streamTech.transcodeAudioChannels),
			formatStreamDecision(streamTech.audioDecision)
		]
			.filter(Boolean)
			.join(' · ') || '—'
	);
}

/** Builds a compact player platform / app string (e.g. `Apple TV · Plex for Apple TV`). */
export function formatPlayerPlatformApp(player: {
	playerPlatform?: string | null;
	playerProduct?: string | null;
}): string {
	return [player.playerPlatform, player.playerProduct].filter(Boolean).join(' · ') || '—';
}

/** Builds a compact player network string (e.g. `LAN · 192.168.1.50`). */
export function formatPlayerNetwork(player: {
	location?: string | null;
	ipAddress?: string | null;
}): string {
	return [player.location?.toUpperCase(), player.ipAddress].filter(Boolean).join(' · ') || '—';
}

let cachedPluralRules: { locale: string | undefined; rules: Intl.PluralRules } | null = null;

function getPluralRules(locale?: string): Intl.PluralRules {
	if (!cachedPluralRules || cachedPluralRules.locale !== locale) {
		cachedPluralRules = { locale, rules: new Intl.PluralRules(locale) };
	}
	return cachedPluralRules.rules;
}

/** Picks singular or plural form using the active locale's `Intl.PluralRules`. */
export function pluralize(count: number, singular: string, plural: string, locale?: string): string {
	return getPluralRules(locale).select(count) === 'one' ? singular : plural;
}

/** Formats a locale-grouped number with its pluralised noun (e.g. "1 active user", "2 active users"). */
export function formatCount(count: number, singular: string, plural: string, locale?: string): string {
	return `${count.toLocaleString(locale)} ${pluralize(count, singular, plural, locale)}`;
}

export interface ActiveStreamHeaderBadge {
	label: string;
	tone: 'success' | 'warning' | 'neutral' | 'accent';
	pulse: boolean;
	stale?: boolean;
}

/** Formats the user profile header stream status pill (state-aware, never bare "WATCHING <title>"). */
export function formatActiveStreamBadge(
	stream: Pick<ActiveStreamDto, 'state' | 'serverName' | 'media'>,
	includeServer = false,
	options: { live?: boolean } = {}
): ActiveStreamHeaderBadge {
	const live = options.live ?? true;
	const stateNorm = (stream.state ?? '').trim().toLowerCase();
	let stateLabel: string;
	let tone: ActiveStreamHeaderBadge['tone'];
	let pulse: boolean;
	if (stateNorm === 'paused') {
		stateLabel = 'Paused';
		tone = 'neutral';
		pulse = false;
	} else if (stateNorm === 'buffering') {
		stateLabel = 'Buffering';
		tone = 'warning';
		pulse = true;
	} else {
		stateLabel = 'Playing';
		tone = 'success';
		pulse = true;
	}

	const { media } = stream;
	const mediaType = media.mediaType.trim().toLowerCase();
	if (mediaType === 'live_tv' && stateNorm !== 'paused' && stateNorm !== 'buffering') {
		stateLabel = 'Live';
		tone = 'accent';
		pulse = true;
	}
	let mediaLabel = media.title;
	if (mediaType === 'episode' && media.grandparentTitle) {
		const s = media.parentIndex != null ? `S${pad2(media.parentIndex)}` : '';
		const e = media.mediaIndex != null ? `E${pad2(media.mediaIndex)}` : '';
		const code = `${s}${e}`;
		mediaLabel = code ? `${media.grandparentTitle} ${code}` : `${media.grandparentTitle} · ${media.title}`;
	} else if (mediaType === 'track') {
		const trackPrefix = media.grandparentTitle?.trim() || media.parentTitle?.trim() || null;
		mediaLabel = trackPrefix ? `${trackPrefix} · ${media.title}` : media.title;
	} else if (mediaType === 'live_tv') {
		const channel = media.grandparentTitle?.trim() || null;
		const program = media.title.trim();
		if (channel && program && channel.toLowerCase() !== program.toLowerCase()) {
			mediaLabel = `${channel} · ${program}`;
		} else {
			mediaLabel = channel || program || 'Live TV';
		}
	}

	const parts = [stateLabel, mediaLabel];
	if (includeServer && stream.serverName?.trim()) {
		parts.push(stream.serverName.trim());
	}
	if (!live) {
		parts.push('Stale');
		return { label: parts.join(' · '), tone: 'neutral', pulse: false, stale: true };
	}
	return { label: parts.join(' · '), tone, pulse };
}

/** Summarizes a user's active streams into a card-level status badge respecting SSE liveness and server staleness. */
export function summarizeUserStreamsBadge(
	streams: ReadonlyArray<Pick<ActiveStreamDto, 'state' | 'serverId'>>,
	options: {
		live: boolean;
		staleServerIds?: ReadonlySet<string>;
		allServersStale?: boolean;
		fallbackCount?: number;
	}
): ActiveStreamHeaderBadge | null {
	if (streams.length > 0) {
		const hasFreshStream =
			options.live &&
			!options.allServersStale &&
			streams.some((s) => !options.staleServerIds?.has(s.serverId));
		const hasBuffering = streams.some((s) => (s.state ?? '').trim().toLowerCase() === 'buffering');
		const hasPlaying = streams.some((s) => {
			const norm = (s.state ?? '').trim().toLowerCase();
			return norm !== 'paused' && norm !== 'buffering';
		});
		const stateLabel = hasBuffering ? 'Buffering' : hasPlaying ? 'Playing' : 'Paused';
		const baseLabel = streams.length > 1 ? `${stateLabel} · ${streams.length}` : stateLabel;
		if (!hasFreshStream) {
			return { label: `${baseLabel} · Stale`, tone: 'neutral', pulse: false, stale: true };
		}
		if (hasBuffering) {
			return { label: baseLabel, tone: 'warning', pulse: true, stale: false };
		}
		if (hasPlaying) {
			return { label: baseLabel, tone: 'success', pulse: true, stale: false };
		}
		return { label: baseLabel, tone: 'neutral', pulse: false, stale: false };
	}

	if (!options.live && (options.fallbackCount ?? 0) > 0) {
		const count = options.fallbackCount!;
		return {
			label: count > 1 ? `Active · ${count} · Stale` : 'Active · Stale',
			tone: 'neutral',
			pulse: false,
			stale: true
		};
	}

	return null;
}

function isoDateToUtcEpochDay(isoDate: string): number | null {
	const parsed = parseIsoCalendarDate(isoDate);
	if (!parsed) return null;
	return Math.floor(Date.UTC(Number(parsed.year), parsed.month - 1, parsed.day) / MILLIS_PER_DAY);
}

function utcEpochDayToIsoDate(epochDay: number): string {
	const d = new Date(epochDay * MILLIS_PER_DAY);
	return `${d.getUTCFullYear()}-${pad2(d.getUTCMonth() + 1)}-${pad2(d.getUTCDate())}`;
}

function monthLastDayIso(year: number, month: number): string {
	const lastDay = new Date(Date.UTC(year, month, 0)).getUTCDate();
	return `${String(year).padStart(4, '0')}-${pad2(month)}-${pad2(lastDay)}`;
}

/**
 * Expands sparse play stats so every calendar bucket (`day`, `week`, or `month`) in the range has a slot,
 * filling missing buckets with zero plays/duration. Anchors "today" in `timeZone` when provided (UTC otherwise).
 * Returns `[]` when there are no plays in the range.
 */
export function fillDailyPlaySeries(
	days: DailyPlayStatDto[],
	range: StatsRange,
	nowMs = Date.now(),
	timeZone?: string | null,
	granularity: StatsGranularity = 'day'
): DailyPlayStatDto[] {
	if (days.length === 0) return [];

	if (granularity === 'week') {
		const byWeekStart = new Map<number, DailyPlayStatDto>();
		let minWeek = Infinity;
		let maxWeek = -Infinity;
		for (const bucket of days) {
			const epochDay = isoDateToUtcEpochDay(bucket.date);
			if (epochDay === null) continue;
			const offset = (((epochDay + 3) % 7) + 7) % 7;
			const weekStart = epochDay - offset;
			byWeekStart.set(weekStart, bucket);
			if (weekStart < minWeek) minWeek = weekStart;
			if (weekStart > maxWeek) maxWeek = weekStart;
		}
		if (!Number.isFinite(minWeek) || !Number.isFinite(maxWeek)) return days;
		const filled: DailyPlayStatDto[] = [];
		for (let weekStart = minWeek; weekStart <= maxWeek; weekStart += 7) {
			const existing = byWeekStart.get(weekStart);
			if (existing) {
				filled.push(existing);
			} else {
				filled.push({
					date: utcEpochDayToIsoDate(weekStart),
					endDate: utcEpochDayToIsoDate(weekStart + 6),
					playCount: 0,
					watchDurationSec: 0,
					media: [],
					users: []
				});
			}
		}
		return filled;
	}

	if (granularity === 'month') {
		const byMonth = new Map<number, DailyPlayStatDto>();
		let minMonth = Infinity;
		let maxMonth = -Infinity;
		for (const bucket of days) {
			const parsed = parseIsoCalendarDate(bucket.date);
			if (!parsed) continue;
			const monthKey = Number(parsed.year) * 12 + (parsed.month - 1);
			byMonth.set(monthKey, bucket);
			if (monthKey < minMonth) minMonth = monthKey;
			if (monthKey > maxMonth) maxMonth = monthKey;
		}
		if (!Number.isFinite(minMonth) || !Number.isFinite(maxMonth)) return days;
		const filled: DailyPlayStatDto[] = [];
		for (let monthKey = minMonth; monthKey <= maxMonth; monthKey++) {
			const existing = byMonth.get(monthKey);
			if (existing) {
				filled.push(existing);
			} else {
				const year = Math.floor(monthKey / 12);
				const month = (monthKey % 12) + 1;
				filled.push({
					date: `${String(year).padStart(4, '0')}-${pad2(month)}-01`,
					endDate: monthLastDayIso(year, month),
					playCount: 0,
					watchDurationSec: 0,
					media: [],
					users: []
				});
			}
		}
		return filled;
	}

	const byEpochDay = new Map<number, DailyPlayStatDto>();
	let minDataDay = Infinity;
	let maxDataDay = -Infinity;

	for (const day of days) {
		const epochDay = isoDateToUtcEpochDay(day.date);
		if (epochDay === null) continue;
		byEpochDay.set(epochDay, day);
		if (epochDay < minDataDay) minDataDay = epochDay;
		if (epochDay > maxDataDay) maxDataDay = epochDay;
	}

	if (!Number.isFinite(minDataDay) || !Number.isFinite(maxDataDay)) {
		return days;
	}

	const rangeDays = range === '7d' ? 7 : range === '30d' ? 30 : range === '90d' ? 90 : null;
	let startDay: number;
	let endDay: number;

	if (rangeDays === null) {
		startDay = minDataDay;
		endDay = maxDataDay;
	} else {
		const todayDay =
			timeZone !== undefined
				? (isoDateToUtcEpochDay(formatIsoDateInTimeZone(nowMs, timeZone)) ??
					Math.floor(nowMs / MILLIS_PER_DAY))
				: Math.floor(nowMs / MILLIS_PER_DAY);
		if (maxDataDay >= todayDay - (rangeDays - 1) && maxDataDay <= todayDay) {
			endDay = todayDay;
			startDay = Math.min(minDataDay, todayDay - (rangeDays - 1));
		} else {
			endDay = maxDataDay;
			startDay = Math.min(minDataDay, maxDataDay - (rangeDays - 1));
		}
	}

	const filled: DailyPlayStatDto[] = [];
	for (let epochDay = startDay; epochDay <= endDay; epochDay++) {
		const existing = byEpochDay.get(epochDay);
		if (existing) {
			filled.push(existing);
		} else {
			filled.push({
				date: utcEpochDayToIsoDate(epochDay),
				playCount: 0,
				watchDurationSec: 0,
				media: [],
				users: []
			});
		}
	}
	return filled;
}

export function isLiveTvMedia(mediaType: string | null | undefined): boolean {
	return (mediaType ?? '').trim().toLowerCase() === 'live_tv';
}

export function isTrackMedia(mediaType: string | null | undefined): boolean {
	return (mediaType ?? '').trim().toLowerCase() === 'track';
}

export function filterStreamsByCapabilities<T extends { media?: { mediaType?: string | null } | null }>(
	streams: ReadonlyArray<T>,
	options: { musicEnabled: boolean; liveTvEnabled: boolean }
): T[] {
	return streams.filter(
		(s) =>
			(options.liveTvEnabled || !isLiveTvMedia(s.media?.mediaType)) &&
			(options.musicEnabled || !isTrackMedia(s.media?.mediaType))
	);
}

/** Live TV plays have no bounded historical completion percentage (broadcast clock time is not completion). */
export function hasHistoricalCompletion(mediaType: string | null | undefined): boolean {
	return !isLiveTvMedia(mediaType);
}

/** Formats elapsed watching duration for unbounded live streams (e.g. "Watching < 1m", "Watching 14m", "Watching 1h 20m"). */
export function formatElapsedWatching(
	startedAtMs: number | null | undefined,
	nowMs: number
): string | null {
	if (startedAtMs == null || !Number.isFinite(startedAtMs) || startedAtMs <= 0) return null;
	const elapsedSec = Math.max(0, Math.floor((nowMs - startedAtMs) / 1000));
	if (elapsedSec < 60) return 'Watching < 1m';
	const totalMin = Math.floor(elapsedSec / 60);
	if (totalMin < 60) return `Watching ${totalMin}m`;
	const hours = Math.floor(totalMin / 60);
	const mins = totalMin % 60;
	return mins > 0 ? `Watching ${hours}h ${mins}m` : `Watching ${hours}h`;
}

export function formatMediaTitle(media: {
	mediaType: string;
	title: string;
	parentTitle?: string | null;
	grandparentTitle?: string | null;
	parentIndex?: number | null;
	mediaIndex?: number | null;
	year?: number | null;
}): { primary: string; secondary: string } {
	const mediaType = media.mediaType.trim().toLowerCase();
	if (mediaType === 'episode' && media.grandparentTitle) {
		const s = media.parentIndex != null ? `S${String(media.parentIndex).padStart(2, '0')}` : '';
		const e = media.mediaIndex != null ? `E${String(media.mediaIndex).padStart(2, '0')}` : '';
		const code = [s, e].filter(Boolean).join(' · ');
		return {
			primary: media.grandparentTitle,
			secondary: code ? `${code} — ${media.title}` : media.title
		};
	}
	if (mediaType === 'track') {
		const trackMeta = [media.grandparentTitle?.trim(), media.parentTitle?.trim()].filter(Boolean).join(' · ');
		if (trackMeta) {
			return {
				primary: media.title,
				secondary: trackMeta
			};
		}
	}
	if (mediaType === 'live_tv') {
		const channel = media.grandparentTitle?.trim() || null;
		const program = media.title.trim();
		if (channel && program && channel.toLowerCase() !== program.toLowerCase()) {
			return {
				primary: channel,
				secondary: program
			};
		}
		return {
			primary: channel || program || 'Live TV',
			secondary: 'Live TV'
		};
	}
	const typeLabel = mediaType.replace('_', ' ');
	return {
		primary: media.title,
		secondary: [media.year, typeLabel.charAt(0).toUpperCase() + typeLabel.slice(1)].filter(Boolean).join(' · ')
	};
}

/**
 * Name shown for a media user in history and stats. A user who no longer has access to their server keeps their history
 * but has no user page, so they are labelled "(deactivated)" and callers render no link.
 */
export function mediaUserLabel(name: string, deactivated: boolean | null | undefined): string {
	return deactivated ? `${name} (deactivated)` : name;
}

export function safeInitial(name: string | null | undefined): string {
	const trimmed = (name ?? '').trim();
	return trimmed ? trimmed[0].toUpperCase() : '?';
}

/** Returns up to two uppercase initials for avatar fallbacks (e.g. "Yuki Tanaka" -> "YT", "diana" -> "D"). */
export function safeInitials(name: string | null | undefined): string {
	const trimmed = (name ?? '').trim();
	if (!trimmed) return '?';
	const parts = trimmed.split(/[\s._-]+/).filter(Boolean);
	if (parts.length >= 2) {
		return (parts[0][0] + parts[parts.length - 1][0]).toUpperCase();
	}
	return trimmed[0].toUpperCase();
}

export const MIN_PASSWORD_LENGTH = 12;

export function validatePassword(password: string): string | null {
	const missing: string[] = [];
	if (password.length < MIN_PASSWORD_LENGTH) {
		missing.push(`at least ${MIN_PASSWORD_LENGTH} characters`);
	}
	if (!/[a-z]/.test(password)) {
		missing.push('at least 1 lowercase letter');
	}
	if (!/[A-Z]/.test(password)) {
		missing.push('at least 1 uppercase letter');
	}
	if (!/[0-9]/.test(password)) {
		missing.push('at least 1 digit');
	}
	return missing.length === 0 ? null : `Password must contain ${missing.join(', ')}.`;
}

export type ApiKeyExpiryPreset = 'never' | '7d' | '30d' | '90d' | '365d' | 'custom';
export type ApiKeyLifecycleStatus = 'ACTIVE' | 'EXPIRED' | 'REVOKED';

const MILLIS_PER_DAY = 86_400_000;

export const API_KEY_EXPIRY_PRESETS: ReadonlyArray<{ value: ApiKeyExpiryPreset; label: string }> = [
	{ value: 'never', label: 'Never expires' },
	{ value: '7d', label: '7 days' },
	{ value: '30d', label: '30 days' },
	{ value: '90d', label: '90 days' },
	{ value: '365d', label: '1 year (365 days)' },
	{ value: 'custom', label: 'Custom date…' }
];

export function resolveApiKeyExpiresAtMs(
	preset: ApiKeyExpiryPreset,
	customDate = '',
	nowMs = Date.now(),
	timeZone?: string | null
): number | null {
	switch (preset) {
		case 'never':
			return null;
		case '7d':
			return nowMs + 7 * MILLIS_PER_DAY;
		case '30d':
			return nowMs + 30 * MILLIS_PER_DAY;
		case '90d':
			return nowMs + 90 * MILLIS_PER_DAY;
		case '365d':
			return nowMs + 365 * MILLIS_PER_DAY;
		case 'custom': {
			const bounds = zonedDateBoundsMs(customDate, timeZone);
			if (!bounds) return Number.NaN;
			return bounds.endOfDayMs > nowMs ? bounds.endOfDayMs : Number.NaN;
		}
	}
}

export function getApiKeyStatus(
	key: { revokedAtMs?: number | null; expiresAtMs?: number | null },
	nowMs = Date.now()
): ApiKeyLifecycleStatus {
	if (key.revokedAtMs != null) return 'REVOKED';
	if (key.expiresAtMs != null && key.expiresAtMs <= nowMs) return 'EXPIRED';
	return 'ACTIVE';
}

export function formatApiKeyExpiry(
	expiresAtMs: number | null | undefined,
	nowMs = Date.now(),
	prefs?: UserDateTimePrefs
): string {
	if (expiresAtMs == null) return 'Never expires';
	const dateText = formatDatePart(expiresAtMs, prefs?.dateFormat, prefs?.timeZone);
	if (expiresAtMs <= nowMs) {
		if (prefs?.relativeTimestamps === false) {
			return `Expired ${dateText}`;
		}
		return `Expired ${formatRelativeTime(expiresAtMs, nowMs, prefs)}`;
	}
	const diffMs = expiresAtMs - nowMs;
	let countdown: string;
	if (diffMs < 60_000) {
		countdown = 'in <1m';
	} else if (diffMs < 3_600_000) {
		countdown = `in ${Math.ceil(diffMs / 60_000)}m`;
	} else if (diffMs < MILLIS_PER_DAY) {
		countdown = `in ${Math.ceil(diffMs / 3_600_000)}h`;
	} else {
		countdown = `in ${Math.ceil(diffMs / MILLIS_PER_DAY)}d`;
	}
	return `Expires ${dateText} (${countdown})`;
}

export type PaginationItem = number | 'ellipsis';

/** Builds a compact, bounded sequence of 1-based page numbers with `'ellipsis'` markers. */
export function buildPaginationItems(currentPage: number, totalPages: number): PaginationItem[] {
	const total = Math.floor(totalPages);
	if (total <= 0) return [];
	if (total <= 7) {
		return Array.from({ length: total }, (_, idx) => idx + 1);
	}
	const current = Math.min(Math.max(1, Math.floor(currentPage)), total);
	if (current <= 4) {
		return [1, 2, 3, 4, 5, 'ellipsis', total];
	}
	if (current >= total - 3) {
		return [1, 'ellipsis', total - 4, total - 3, total - 2, total - 1, total];
	}
	return [1, 'ellipsis', current - 1, current, current + 1, 'ellipsis', total];
}

/**
 * Returns false on coarse-pointer (touch) primary inputs so opening a modal or
 * advancing a wizard step doesn't immediately pop the mobile virtual keyboard.
 */
export function shouldAutoFocusInput(): boolean {
	if (typeof window === 'undefined' || typeof window.matchMedia !== 'function') return true;
	return !window.matchMedia('(pointer: coarse)').matches;
}
