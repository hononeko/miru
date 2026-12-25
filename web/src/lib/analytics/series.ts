import type { DailyPlayStatDto, StatsGranularity, StatsRange } from '$api/types';
import { formatIsoDateInTimeZone, parseIsoCalendarDate } from '$lib/format/datetime';

const MILLIS_PER_DAY = 86_400_000;

function pad2(n: number): string {
	return String(n).padStart(2, '0');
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
