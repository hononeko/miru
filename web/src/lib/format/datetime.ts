import type {
	DailyPlayStatDto,
	DateFormatPreference,
	StatsGranularity,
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

const MINUTE_MS = 60_000;
const DAY_MS = 86_400_000;

const zonedPartsFormatterCache = new Map<string, Intl.DateTimeFormat>();
const shortTzFormatterCache = new Map<string, Intl.DateTimeFormat>();

function pad2(n: number): string {
	return String(n).padStart(2, '0');
}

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

export function parseIsoCalendarDate(
	isoDate: string
): { year: string; month: number; day: number } | null {
	const match = ISO_CALENDAR_DATE_RE.exec(isoDate.trim());
	if (!match) return null;
	const month = Number(match[2]);
	const day = Number(match[3]);
	if (month < 1 || month > 12 || day < 1 || day > 31) return null;
	return { year: match[1], month, day };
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

export function formatDatePart(
	timestampMs: number,
	dateFormat: DateFormatPreference = 'iso',
	timeZone?: string | null
): string {
	return formatDateFromParts(getZonedDateTimeParts(timestampMs, timeZone), dateFormat);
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
	return h > 0 ? `${h}:${pad2(m)}:${pad2(s)}` : `${m}:${pad2(s)}`;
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
