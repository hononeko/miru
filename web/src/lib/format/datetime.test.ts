import { describe, expect, it, vi } from 'vitest';
import {
	dateFormatPlaceholder,
	formatActivityBucketHeading,
	formatActivityBucketShort,
	formatCalendarDate,
	formatCalendarMonthDay,
	formatCatalogDuration,
	formatClockMs,
	formatDateTime,
	formatDurationSec,
	formatElapsedWatching,
	formatFullUtc,
	formatHourOfDay,
	formatHourRange,
	formatIsoDateInTimeZone,
	formatPreferencePreview,
	formatRelativeTime,
	formatTimeRange,
	formatTimeRangeFull,
	formatTimestamp,
	formatTimeZoneShortLabel,
	getActivityBucketAxisParts,
	getCalendarDateAxisParts,
	getZonedDateTimeParts,
	parseCalendarDateInput,
	zonedDateBoundsMs,
	zonedDateRangeBoundsMs
} from './datetime';

describe('duration and clock formatters', () => {
	it('formats durations across seconds, minutes, and hours', () => {
		expect(formatDurationSec(0)).toBe('0m');
		expect(formatDurationSec(45)).toBe('45s');
		expect(formatDurationSec(300)).toBe('5m');
		expect(formatDurationSec(3342)).toBe('55m 42s');
		expect(formatDurationSec(7260)).toBe('2h 1m');
	});

	it('formats catalog-scale durations with days once past 48 hours', () => {
		expect(formatCatalogDuration(0)).toBe('0m');
		expect(formatCatalogDuration(7260)).toBe('2h 1m');
		expect(formatCatalogDuration(47 * 3600 + 1800)).toBe('47h 30m');
		expect(formatCatalogDuration(48 * 3600)).toBe('2d');
		expect(formatCatalogDuration(8_486_400)).toBe('98d 5h');
	});

	it('formats playback clock timestamps and elapsed watching timers', () => {
		expect(formatClockMs(0)).toBe('0:00');
		expect(formatClockMs(65_000)).toBe('1:05');
		expect(formatClockMs(4_092_000)).toBe('1:08:12');

		const now = 1_750_000_000_000;
		expect(formatElapsedWatching(null, now)).toBeNull();
		expect(formatElapsedWatching(now - 30_000, now)).toBe('Watching < 1m');
		expect(formatElapsedWatching(now - 14 * 60_000, now)).toBe('Watching 14m');
		expect(formatElapsedWatching(now - 120 * 60_000, now)).toBe('Watching 2h');
		expect(formatElapsedWatching(now - 95 * 60_000, now)).toBe('Watching 1h 35m');
	});
});

describe('date, time, and timestamp formatting', () => {
	it('shows midnight and noon as 12 in 12-hour format', () => {
		const at = (hours: number, minutes: number) =>
			formatDateTime(new Date(2026, 10, 22, hours, minutes).getTime(), {
				dateFormat: 'iso',
				timeFormat: '12h'
			}).slice(11);

		expect(at(0, 0)).toBe('12:00 AM');
		expect(at(0, 7)).toBe('12:07 AM');
		expect(at(1, 0)).toBe('1:00 AM');
		expect(at(11, 59)).toBe('11:59 AM');
		expect(at(12, 0)).toBe('12:00 PM');
		expect(at(12, 30)).toBe('12:30 PM');
		expect(at(13, 0)).toBe('1:00 PM');
		expect(at(23, 59)).toBe('11:59 PM');
	});

	it('formats dates, times, timestamps, relative toggle, and preference preview per user prefs', () => {
		const sample = new Date(2026, 10, 22, 21, 5, 0).getTime();
		const sameDayLater = new Date(2026, 10, 22, 23, 0, 0).getTime();
		const otherDay = new Date(2026, 10, 25, 10, 0, 0).getTime();

		expect(formatDateTime(null)).toBe('—');
		expect(formatFullUtc(null)).toBe('—');
		expect(formatFullUtc(Date.UTC(2026, 10, 22, 21, 5, 3))).toBe('2026-11-22 21:05:03 UTC');
		expect(formatDateTime(sample, { dateFormat: 'iso', timeFormat: '24h' })).toBe('2026-11-22 21:05');
		expect(formatDateTime(sample, { dateFormat: 'mdy', timeFormat: '12h' })).toBe('Nov 22, 2026 9:05 PM');
		expect(formatDateTime(sample, { dateFormat: 'dmy', timeFormat: '12h' })).toBe('22/11/2026 9:05 PM');

		const rangeEndSameDay = new Date(2026, 10, 22, 21, 41, 0).getTime();
		const rangeNextDay = new Date(2026, 10, 23, 0, 15, 0).getTime();
		expect(formatTimeRange(null, null)).toBe('—');
		expect(formatTimeRange(sample, rangeEndSameDay, { dateFormat: 'iso', timeFormat: '24h' })).toBe('21:05–21:41');
		expect(formatTimeRange(sample, rangeEndSameDay, { dateFormat: 'mdy', timeFormat: '12h' })).toBe(
			'9:05 PM–9:41 PM'
		);
		expect(formatTimeRange(sample, sample, { dateFormat: 'iso', timeFormat: '24h' })).toBe('21:05');
		expect(formatTimeRange(sample, sample + 30_000, { dateFormat: 'iso', timeFormat: '24h' })).toBe('21:05');
		expect(formatTimeRangeFull(null, null)).toBe('—');
		expect(formatTimeRangeFull(sample, sample, { dateFormat: 'iso', timeFormat: '24h' })).toBe('2026-11-22 21:05');
		expect(formatTimeRangeFull(sample, rangeEndSameDay, { dateFormat: 'iso', timeFormat: '24h' })).toBe(
			'2026-11-22 21:05 – 2026-11-22 21:41'
		);
		expect(formatTimeRange(sample, rangeNextDay, { dateFormat: 'iso', timeFormat: '24h' })).toBe(
			'2026-11-22 21:05 – 2026-11-23 00:15'
		);
		expect(
			formatTimeRange(
				new Date(2026, 10, 23, 0, 2, 0).getTime(),
				rangeNextDay,
				{ dateFormat: 'iso', timeFormat: '24h' },
				sample
			)
		).toBe('2026-11-23 00:02–00:15');

		const prefs = { dateFormat: 'iso', timeFormat: '24h' } as const;
		expect(formatTimestamp(null, prefs, sameDayLater)).toBe('—');
		expect(formatTimestamp(sample, prefs, sample + 30_000)).toBe('just now');
		expect(formatTimestamp(sample, prefs, sample + 12 * 60_000)).toBe('12m ago');
		expect(formatTimestamp(sample, prefs, sameDayLater)).toBe('1h ago');
		expect(formatTimestamp(sample, prefs, otherDay)).toBe('2026-11-22 21:05');
		expect(formatTimestamp(sample, { dateFormat: 'mdy', timeFormat: '12h' }, otherDay)).toBe('Nov 22, 2026 9:05 PM');
		expect(formatTimestamp(sample, { ...prefs, relativeTimestamps: false }, sameDayLater)).toBe('2026-11-22 21:05');
		expect(formatTimestamp(sample, prefs, sample - 5_000)).toBe('just now');
		expect(formatTimestamp(sample, prefs, sample - 60_000)).toBe('2026-11-22 21:05');
		expect(formatTimestamp(Number.POSITIVE_INFINITY, prefs, sample)).toBe('—');

		const now = 1_700_000_000_000;
		expect(formatRelativeTime(null, now)).toBe('Never');
		expect(formatRelativeTime(now - 30_000, now)).toBe('30s ago');
		expect(formatRelativeTime(now - 600_000, now)).toBe('10m ago');
		expect(formatRelativeTime(now - 7_200_000, now)).toBe('2h ago');
		expect(
			formatRelativeTime(sample, sample + 120_000, {
				dateFormat: 'mdy',
				timeFormat: '12h',
				relativeTimestamps: true
			})
		).toBe('2m ago');
		expect(
			formatRelativeTime(sample, sample + 120_000, {
				dateFormat: 'mdy',
				timeFormat: '12h',
				relativeTimestamps: false
			})
		).toBe('Nov 22, 2026 9:05 PM');

		expect(
			formatPreferencePreview({ dateFormat: 'iso', timeFormat: '24h', relativeTimestamps: true }, sample)
		).toBe('2026-11-22 21:05 · 5m ago');
		expect(
			formatPreferencePreview({ dateFormat: 'dmy', timeFormat: '12h', relativeTimestamps: false }, sample)
		).toBe('22/11/2026 9:05 PM');
	});

	it('formats calendar ISO dates, activity buckets, and axis markers without timezone shifts', () => {
		expect(formatCalendarDate('2026-11-04', 'iso')).toBe('2026-11-04');
		expect(formatCalendarDate('2026-11-04', 'mdy')).toBe('Nov 4, 2026');
		expect(formatCalendarDate('2026-11-04', 'dmy')).toBe('04/11/2026');
		expect(formatCalendarDate('invalid', 'mdy')).toBe('invalid');

		expect(formatCalendarMonthDay('2026-11-04', 'iso')).toBe('11-04');
		expect(formatCalendarMonthDay('2026-11-04', 'mdy')).toBe('Nov 4');
		expect(formatCalendarMonthDay('2026-11-04', 'dmy')).toBe('04/11');
		expect(formatCalendarMonthDay('invalid', 'mdy')).toBe('invalid');

		expect(getCalendarDateAxisParts('2025-12-28')).toEqual({ dayLabel: '28', monthLabel: 'Dec' });
		expect(getCalendarDateAxisParts('2025-12-31', '2025-12-28')).toEqual({ dayLabel: '31' });
		expect(getCalendarDateAxisParts('2026-01-02', '2025-12-31')).toEqual({ dayLabel: '02', monthLabel: "Jan '26" });
		expect(getCalendarDateAxisParts('2026-02-01', '2026-01-02')).toEqual({ dayLabel: '01', monthLabel: 'Feb' });

		expect(getActivityBucketAxisParts('2024-01-01', null, 'month')).toEqual({ dayLabel: 'Jan', monthLabel: '2024' });
		expect(getActivityBucketAxisParts('2024-02-01', '2024-01-01', 'month')).toEqual({ dayLabel: 'Feb' });
		expect(getActivityBucketAxisParts('2025-01-01', '2024-12-01', 'month')).toEqual({
			dayLabel: 'Jan',
			monthLabel: '2025'
		});
		expect(formatActivityBucketHeading({ date: '2024-01-01', endDate: '2024-01-31' }, 'month', 'iso')).toBe('Jan 2024');
		expect(formatActivityBucketShort({ date: '2024-01-01', endDate: '2024-01-31' }, 'month', 'iso')).toBe('Jan 2024');
		expect(formatActivityBucketHeading({ date: '2026-01-05', endDate: '2026-01-11' }, 'week', 'iso')).toBe(
			'2026-01-05 – 2026-01-11'
		);
		expect(formatActivityBucketShort({ date: '2026-01-05', endDate: '2026-01-11' }, 'week', 'mdy')).toBe(
			'Jan 5–Jan 11'
		);
	});
});

describe('profile timezone formatting and calendar bounds', () => {
	it('formats timestamps and dates in an explicit profile timezone (including day rollover and fractional offsets)', () => {
		const ts = Date.UTC(2026, 10, 20, 23, 30, 0);
		expect(formatDateTime(ts, { dateFormat: 'iso', timeFormat: '24h', timeZone: 'UTC' })).toBe('2026-11-20 23:30');
		expect(formatDateTime(ts, { dateFormat: 'iso', timeFormat: '24h', timeZone: 'Europe/Berlin' })).toBe(
			'2026-11-21 00:30'
		);
		expect(formatDateTime(ts, { dateFormat: 'mdy', timeFormat: '12h', timeZone: 'America/New_York' })).toBe(
			'Nov 20, 2026 6:30 PM'
		);
		expect(formatDateTime(ts, { dateFormat: 'iso', timeFormat: '24h', timeZone: 'Asia/Kolkata' })).toBe(
			'2026-11-21 05:00'
		);
		expect(
			formatTimestamp(ts, { dateFormat: 'iso', timeFormat: '24h', relativeTimestamps: false, timeZone: 'Asia/Tokyo' })
		).toBe('2026-11-21 08:30');
	});

	it('resolves timezone-aware calendar date bounds, ISO dates, hour ranges, and short timezone labels', () => {
		const ts = Date.UTC(2026, 10, 20, 23, 30, 0);
		expect(formatIsoDateInTimeZone(ts, 'UTC')).toBe('2026-11-20');
		expect(formatIsoDateInTimeZone(ts, 'Europe/Berlin')).toBe('2026-11-21');
		expect(getZonedDateTimeParts(ts, 'Asia/Tokyo')).toMatchObject({
			year: 2026,
			month: 11,
			day: 21,
			hour: 8,
			minute: 30
		});

		expect(zonedDateBoundsMs('2026-11-21', 'Europe/Berlin')).toEqual({
			startOfDayMs: Date.UTC(2026, 10, 20, 23, 0, 0, 0),
			endOfDayMs: Date.UTC(2026, 10, 21, 22, 59, 59, 999)
		});
		expect(zonedDateBoundsMs('2026-02-30', 'Europe/Berlin')).toBeNull();
		expect(zonedDateRangeBoundsMs('2026-02-01', '2026-02-28', 'UTC')).toEqual({
			fromMs: Date.UTC(2026, 1, 1, 0, 0, 0, 0),
			toMs: Date.UTC(2026, 1, 28, 23, 59, 59, 999)
		});

		expect(formatTimeZoneShortLabel('UTC', ts)).toBe('UTC');
		expect(formatTimeZoneShortLabel('Etc/UTC', ts)).toBe('UTC');
		expect(formatTimeZoneShortLabel('Europe/Berlin', ts)).toMatch(/^(CET|GMT\+1)$/);
		expect(formatHourOfDay(0, '24h')).toBe('00:00');
		expect(formatHourOfDay(0, '12h')).toBe('12:00 AM');
		expect(formatHourOfDay(15, '12h')).toBe('3:00 PM');
		expect(formatHourRange(0, 0, '24h')).toBe('00:00–00:59');
		expect(formatHourRange(0, 0, '12h')).toBe('12:00–12:59 AM');
		expect(formatHourRange(20, 23, '12h')).toBe('8:00–11:59 PM');
	});

	it('resolves exact day bounds on midnight DST transitions, fractional offsets, and skipped days', () => {
		expect(zonedDateBoundsMs('2024-04-26', 'Africa/Cairo')).toEqual({
			startOfDayMs: Date.UTC(2024, 3, 25, 22, 0, 0, 0),
			endOfDayMs: Date.UTC(2024, 3, 26, 20, 59, 59, 999)
		});
		expect(zonedDateBoundsMs('2024-10-31', 'Africa/Cairo')).toEqual({
			startOfDayMs: Date.UTC(2024, 9, 30, 21, 0, 0, 0),
			endOfDayMs: Date.UTC(2024, 9, 31, 21, 59, 59, 999)
		});
		expect(zonedDateBoundsMs('2024-03-10', 'America/Havana')).toEqual({
			startOfDayMs: Date.UTC(2024, 2, 10, 5, 0, 0, 0),
			endOfDayMs: Date.UTC(2024, 2, 11, 3, 59, 59, 999)
		});
		expect(zonedDateBoundsMs('2024-11-03', 'America/Havana')).toEqual({
			startOfDayMs: Date.UTC(2024, 10, 3, 4, 0, 0, 0),
			endOfDayMs: Date.UTC(2024, 10, 4, 4, 59, 59, 999)
		});
		expect(zonedDateBoundsMs('2024-04-06', 'America/Santiago')).toEqual({
			startOfDayMs: Date.UTC(2024, 3, 6, 3, 0, 0, 0),
			endOfDayMs: Date.UTC(2024, 3, 7, 3, 59, 59, 999)
		});
		expect(zonedDateBoundsMs('2024-11-21', 'Asia/Kathmandu')).toEqual({
			startOfDayMs: Date.UTC(2024, 10, 20, 18, 15, 0, 0),
			endOfDayMs: Date.UTC(2024, 10, 21, 18, 14, 59, 999)
		});
		expect(zonedDateBoundsMs('2011-12-30', 'Pacific/Apia')).toBeNull();
		expect(zonedDateBoundsMs('2024-11-21', null)).toEqual({
			startOfDayMs: new Date(2024, 10, 21, 0, 0, 0, 0).getTime(),
			endOfDayMs: new Date(2024, 10, 22, 0, 0, 0, 0).getTime() - 1
		});
	});

	it('falls back safely on invalid timezone and transient Intl failure without poisoning caches', () => {
		const ts = Date.UTC(2026, 10, 20, 14, 30, 0);
		expect(formatTimeZoneShortLabel('Mars/Olympus', ts)).toBe(formatTimeZoneShortLabel(null, ts));

		const aucklandTs = Date.UTC(2026, 10, 30, 23, 30, 0);
		const spy = vi.spyOn(Intl, 'DateTimeFormat').mockImplementationOnce(function () {
			throw new RangeError('transient Intl failure');
		} as unknown as typeof Intl.DateTimeFormat);
		try {
			expect(formatIsoDateInTimeZone(aucklandTs, 'Pacific/Auckland')).toMatch(/^\d{4}-\d{2}-\d{2}$/);
		} finally {
			spy.mockRestore();
		}
		expect(formatIsoDateInTimeZone(aucklandTs, 'Pacific/Auckland')).toBe('2026-12-01');
	});
});

describe('dateFormatPlaceholder and parseCalendarDateInput', () => {
	it('returns placeholders matching each date format preference', () => {
		expect(dateFormatPlaceholder('iso')).toBe('YYYY-MM-DD');
		expect(dateFormatPlaceholder('mdy')).toBe('MMM D, YYYY');
		expect(dateFormatPlaceholder('dmy')).toBe('DD/MM/YYYY');
	});

	it('parses ISO, DMY, and MDY user inputs with strict and lenient rules', () => {
		expect(parseCalendarDateInput('2026-10-15', 'iso')).toBe('2026-10-15');
		expect(parseCalendarDateInput('2026-10-15', 'iso', { strict: true })).toBe('2026-10-15');
		expect(parseCalendarDateInput('2026-1-5', 'iso')).toBe('2026-01-05');
		expect(parseCalendarDateInput('2026-1-5', 'iso', { strict: true })).toBeNull();
		expect(parseCalendarDateInput('2026-02-30', 'iso')).toBeNull();

		expect(parseCalendarDateInput('15/10/2026', 'dmy', { strict: true })).toBe('2026-10-15');
		expect(parseCalendarDateInput('5/10/2026', 'dmy', { strict: true })).toBeNull();
		expect(parseCalendarDateInput('5/10/2026', 'dmy')).toBe('2026-10-05');
		expect(parseCalendarDateInput('15-10-2026', 'dmy')).toBe('2026-10-15');
		expect(parseCalendarDateInput('15.10.2026', 'dmy')).toBe('2026-10-15');
		expect(parseCalendarDateInput('2026-10-15', 'dmy', { strict: true })).toBe('2026-10-15');
		expect(parseCalendarDateInput('31/04/2026', 'dmy')).toBeNull();

		expect(parseCalendarDateInput('Oct 15, 2026', 'mdy', { strict: true })).toBe('2026-10-15');
		expect(parseCalendarDateInput('Oct 5, 2026', 'mdy', { strict: true })).toBe('2026-10-05');
		expect(parseCalendarDateInput('October 15, 2026', 'mdy')).toBe('2026-10-15');
		expect(parseCalendarDateInput('sept 9 2026', 'mdy')).toBe('2026-09-09');
		expect(parseCalendarDateInput('sept 9 2026', 'mdy', { strict: true })).toBeNull();
		expect(parseCalendarDateInput('10/15/2026', 'mdy', { strict: true })).toBe('2026-10-15');
		expect(parseCalendarDateInput('10/5/2026', 'mdy', { strict: true })).toBeNull();
		expect(parseCalendarDateInput('10/5/2026', 'mdy')).toBe('2026-10-05');
		expect(parseCalendarDateInput('2026-10-15', 'mdy', { strict: true })).toBe('2026-10-15');
		expect(parseCalendarDateInput('Feb 29, 2024', 'mdy')).toBe('2024-02-29');
		expect(parseCalendarDateInput('Feb 29, 2025', 'mdy')).toBeNull();
	});
});
