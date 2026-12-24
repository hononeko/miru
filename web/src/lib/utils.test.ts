import { describe, expect, it, vi } from 'vitest';
import {
	buildPaginationItems,
	dateFormatPlaceholder,
	fillDailyPlaySeries,
	formatActivityBucketHeading,
	formatActivityBucketShort,
	getActivityBucketAxisParts,
	zonedDateRangeBoundsMs,
	formatActiveStreamBadge,
	formatStatPercent,
	statBarWidth,
	formatApiKeyExpiry,
	formatBandwidthKbps,
	formatBytes,
	formatCalendarDate,
	formatCalendarMonthDay,
	formatCatalogDuration,
	formatClockMs,
	formatCount,
	formatDateTime,
	formatDurationSec,
	formatElapsedWatching,
	formatHourOfDay,
	formatHourRange,
	formatIsoDateInTimeZone,
	formatMediaTitle,
	formatPlayerNetwork,
	formatPreferencePreview,
	formatRelativeTime,
	formatStreamDecision,
	formatSubtitleDecision,
	formatTimeRange,
	formatTimeRangeFull,
	formatTimeZoneShortLabel,
	formatTimestamp,
	formatViewerPlayerSuffix,
	getApiKeyStatus,
	getCalendarDateAxisParts,
	getDecisionMeta,
	getZonedDateTimeParts,
	hasHistoricalCompletion,
	isLiveTvMedia,
	isTrackMedia,
	mediaUserLabel,
	parseCalendarDateInput,
	safeHttpUrl,
	pluralize,
	resolveApiKeyExpiresAtMs,
	sortActiveStreams,
	streamAttentionRank,
	safeInitial,
	safeInitials,
	validatePassword,
	zonedDateBoundsMs
} from './utils';

describe('Miru telemetry formatters', () => {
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

	it('formats playback clock timestamps', () => {
		expect(formatClockMs(0)).toBe('0:00');
		expect(formatClockMs(65_000)).toBe('1:05');
		expect(formatClockMs(4_092_000)).toBe('1:08:12');
	});

	it('formats byte sizes and bandwidth cleanly', () => {
		expect(formatBytes(0)).toBe('0 B');
		expect(formatBytes(1_073_741_824)).toBe('1.0 GB');
		expect(formatBytes(18.4 * 1024 ** 4)).toBe('18.4 TB');
		expect(formatBandwidthKbps(850)).toBe('850 kbps');
		expect(formatBandwidthKbps(24_800)).toBe('24.8 Mbps');
	});

	it('formats subtitle decisions without leaking raw none/ignore values', () => {
		expect(formatSubtitleDecision('none', null)).toBeNull();
		expect(formatSubtitleDecision('ignore', null)).toBeNull();
		expect(formatSubtitleDecision('none', 'srt')).toBe('SRT');
		expect(formatSubtitleDecision('burn', 'pgs')).toBe('Burn-in (PGS)');
		expect(formatSubtitleDecision('copy', 'ass')).toBe('Copy (ASS)');
		expect(formatSubtitleDecision('transcode', 'srt')).toBe('Transcode (SRT)');
		expect(formatSubtitleDecision('custom', null)).toBe('Custom');
	});

	it('maps stream decisions and HW transcode flags cleanly with consistent long and short labels', () => {
		expect(getDecisionMeta('direct_play', false)).toEqual({
			label: 'Direct Play',
			shortLabel: 'Direct Play',
			tone: 'direct-play',
			kind: 'direct_play'
		});
		expect(getDecisionMeta('direct_stream', false)).toEqual({
			label: 'Direct Stream',
			shortLabel: 'Direct Stream',
			tone: 'direct-stream',
			kind: 'direct_stream'
		});
		expect(getDecisionMeta('transcode', true)).toEqual({
			label: 'HW Transcode',
			shortLabel: 'HW Transcode',
			tone: 'hw-transcode',
			kind: 'hw_transcode'
		});
		expect(getDecisionMeta('transcode', false)).toEqual({
			label: 'SW Transcode',
			shortLabel: 'SW Transcode',
			tone: 'sw-transcode',
			kind: 'sw_transcode'
		});
		// Video copied/direct-streamed + audio transcoded -> Direct Stream
		expect(
			getDecisionMeta('transcode', false, {
				videoDecision: 'direct_stream',
				audioDecision: 'transcode',
				mediaType: 'movie'
			})
		).toEqual({
			label: 'Direct Stream',
			shortLabel: 'Direct Stream',
			tone: 'direct-stream',
			kind: 'direct_stream'
		});
		expect(
			getDecisionMeta('transcode', true, {
				videoDecision: 'copy',
				audioDecision: 'transcode',
				mediaType: 'episode'
			})
		).toEqual({
			label: 'Direct Stream',
			shortLabel: 'Direct Stream',
			tone: 'direct-stream',
			kind: 'direct_stream'
		});
		// Audio-only media (tracks) -> Audio Transcode with calm tone
		expect(
			getDecisionMeta('transcode', false, {
				videoDecision: null,
				audioDecision: 'transcode',
				mediaType: 'track'
			})
		).toEqual({
			label: 'Audio Transcode',
			shortLabel: 'Audio Transcode',
			tone: 'direct-stream',
			kind: 'audio_transcode'
		});
		expect(
			getDecisionMeta('transcode', false, {
				videoDecision: null,
				audioDecision: null,
				mediaType: 'track'
			})
		).toEqual({
			label: 'Audio Transcode',
			shortLabel: 'Audio Transcode',
			tone: 'direct-stream',
			kind: 'audio_transcode'
		});
		// Video SW transcode stays SW Transcode
		expect(
			getDecisionMeta('transcode', false, {
				videoDecision: 'transcode',
				audioDecision: 'copy',
				mediaType: 'movie'
			})
		).toEqual({
			label: 'SW Transcode',
			shortLabel: 'SW Transcode',
			tone: 'sw-transcode',
			kind: 'sw_transcode'
		});

		expect(formatStreamDecision('direct_play')).toBe('Direct Play');
		expect(formatStreamDecision('direct_stream')).toBe('Direct Stream');
		expect(formatStreamDecision('copy')).toBe('Direct Stream');
		expect(formatStreamDecision('transcode')).toBe('Transcode');
		expect(formatStreamDecision('transcode', true)).toBe('HW Transcode');
		expect(formatStreamDecision('transcode', false)).toBe('SW Transcode');
		expect(formatStreamDecision(null)).toBeNull();
		expect(getDecisionMeta('audio_transcode')).toEqual({
			label: 'Audio Transcode',
			shortLabel: 'Audio Transcode',
			tone: 'direct-stream',
			kind: 'audio_transcode'
		});
		expect(formatStreamDecision('audio_transcode')).toBe('Audio Transcode');
	});

	it('pluralises counts using Intl.PluralRules', () => {
		expect(pluralize(1, 'active user', 'active users', 'en-US')).toBe('active user');
		expect(pluralize(0, 'active user', 'active users', 'en-US')).toBe('active users');
		expect(pluralize(2, 'active user', 'active users', 'en-US')).toBe('active users');
		expect(formatCount(1, 'play', 'plays', 'en-US')).toBe('1 play');
		expect(formatCount(1250, 'play', 'plays', 'en-US')).toBe('1,250 plays');
	});

	it('formats user profile active stream header badges with playback state and optional server name', () => {
		const episode = {
			ratingKey: 'rk-1',
			mediaType: 'episode',
			title: 'Tomorrow',
			grandparentTitle: 'The Bear',
			parentIndex: 3,
			mediaIndex: 1,
			durationMs: 1_800_000
		};
		expect(formatActiveStreamBadge({ state: 'paused', serverName: 'Home Plex', media: episode }, false)).toEqual({
			label: 'Paused · The Bear S03E01',
			tone: 'neutral',
			pulse: false
		});
		expect(formatActiveStreamBadge({ state: 'playing', serverName: 'Home Plex', media: episode }, true)).toEqual({
			label: 'Playing · The Bear S03E01 · Home Plex',
			tone: 'success',
			pulse: true
		});
		expect(formatActiveStreamBadge({ state: 'buffering', serverName: null, media: { ...episode, mediaType: 'movie', title: 'Dune' } }, false)).toEqual({
			label: 'Buffering · Dune',
			tone: 'warning',
			pulse: true
		});
	});

	it('fills zero-play days across 7d, 30d, 90d, and all ranges', () => {
		const nowMs = Date.UTC(2026, 10, 20, 12, 0, 0); // 2026-11-20 UTC
		expect(fillDailyPlaySeries([], '30d', nowMs)).toEqual([]);

		const sparse = [
			{ date: '2026-11-09', playCount: 2, watchDurationSec: 3_600, media: [], users: [] },
			{ date: '2026-11-14', playCount: 1, watchDurationSec: 1_800, media: [], users: [] }
		];

		const filled30 = fillDailyPlaySeries(sparse, '30d', nowMs);
		expect(filled30).toHaveLength(30);
		expect(filled30[0].date).toBe('2026-10-22');
		expect(filled30[0].playCount).toBe(0);
		expect(filled30.find((d) => d.date === '2026-11-09')?.playCount).toBe(2);
		expect(filled30.find((d) => d.date === '2026-11-10')?.playCount).toBe(0);
		expect(filled30.find((d) => d.date === '2026-11-14')?.playCount).toBe(1);
		expect(filled30.at(-1)?.date).toBe('2026-11-20');
		expect(filled30.at(-1)?.playCount).toBe(0);

		const filled7 = fillDailyPlaySeries(
			[{ date: '2026-11-18', playCount: 3, watchDurationSec: 5_000, media: [], users: [] }],
			'7d',
			nowMs
		);
		expect(filled7).toHaveLength(7);
		expect(filled7[0].date).toBe('2026-11-14');
		expect(filled7.at(-1)?.date).toBe('2026-11-20');

		const filled90 = fillDailyPlaySeries(sparse, '90d', nowMs);
		expect(filled90).toHaveLength(90);

		const filledAll = fillDailyPlaySeries(sparse, 'all', nowMs);
		expect(filledAll.map((d) => d.date)).toEqual([
			'2026-11-09',
			'2026-11-10',
			'2026-11-11',
			'2026-11-12',
			'2026-11-13',
			'2026-11-14'
		]);
	});

	it('fills zero-play coarse week and month buckets and formats their labels and range bounds', () => {
		const sparseWeeks = [
			{ date: '2026-01-05', endDate: '2026-01-11', playCount: 4, watchDurationSec: 3_600, media: [], users: [] },
			{ date: '2026-01-19', endDate: '2026-01-25', playCount: 2, watchDurationSec: 1_800, media: [], users: [] }
		];
		const filledWeeks = fillDailyPlaySeries(sparseWeeks, 'all', Date.UTC(2026, 1, 1), 'UTC', 'week');
		expect(filledWeeks.map((b) => `${b.date}..${b.endDate}:${b.playCount}`)).toEqual([
			'2026-01-05..2026-01-11:4',
			'2026-01-12..2026-01-18:0',
			'2026-01-19..2026-01-25:2'
		]);

		const sparseMonths = [
			{ date: '2024-01-01', endDate: '2024-01-31', playCount: 10, watchDurationSec: 7_200, media: [], users: [] },
			{ date: '2024-03-01', endDate: '2024-03-31', playCount: 5, watchDurationSec: 3_600, media: [], users: [] }
		];
		const filledMonths = fillDailyPlaySeries(sparseMonths, 'all', Date.UTC(2024, 3, 1), 'UTC', 'month');
		expect(filledMonths.map((b) => `${b.date}..${b.endDate}:${b.playCount}`)).toEqual([
			'2024-01-01..2024-01-31:10',
			'2024-02-01..2024-02-29:0',
			'2024-03-01..2024-03-31:5'
		]);

		expect(getActivityBucketAxisParts('2024-01-01', null, 'month')).toEqual({ dayLabel: 'Jan', monthLabel: '2024' });
		expect(getActivityBucketAxisParts('2024-02-01', '2024-01-01', 'month')).toEqual({ dayLabel: 'Feb' });
		expect(getActivityBucketAxisParts('2025-01-01', '2024-12-01', 'month')).toEqual({ dayLabel: 'Jan', monthLabel: '2025' });
		expect(formatActivityBucketHeading(sparseMonths[0], 'month', 'iso')).toBe('Jan 2024');
		expect(formatActivityBucketShort(sparseMonths[0], 'month', 'iso')).toBe('Jan 2024');
		expect(formatActivityBucketHeading(sparseWeeks[0], 'week', 'iso')).toBe('2026-01-05 – 2026-01-11');
		expect(formatActivityBucketShort(sparseWeeks[0], 'week', 'mdy')).toBe('Jan 5–Jan 11');

		const bounds = zonedDateRangeBoundsMs('2026-02-01', '2026-02-28', 'UTC');
		expect(bounds).toEqual({
			fromMs: Date.UTC(2026, 1, 1, 0, 0, 0, 0),
			toMs: Date.UTC(2026, 1, 28, 23, 59, 59, 999)
		});
	});

	it('formats episode, movie, and track titles', () => {
		expect(
			formatMediaTitle({
				mediaType: 'episode',
				title: "Trojan's Horse",
				grandparentTitle: 'Severance',
				parentIndex: 2,
				mediaIndex: 5
			})
		).toEqual({
			primary: 'Severance',
			secondary: "S02 · E05 — Trojan's Horse"
		});

		expect(
			formatMediaTitle({
				mediaType: 'movie',
				title: 'Dune: Part Two',
				year: 2024
			})
		).toEqual({
			primary: 'Dune: Part Two',
			secondary: '2024 · Movie'
		});

		expect(
			formatMediaTitle({
				mediaType: 'TRACK',
				title: 'Feather',
				parentTitle: 'Modal Soul',
				grandparentTitle: null
			})
		).toEqual({
			primary: 'Feather',
			secondary: 'Modal Soul'
		});

		expect(
			formatActiveStreamBadge(
				{
					state: 'playing',
					serverName: null,
					media: {
						ratingKey: 'trk-1',
						mediaType: 'TRACK',
						title: 'Feather',
						parentTitle: 'Modal Soul',
						grandparentTitle: null,
						durationMs: 180_000
					}
				},
				false
			)
		).toEqual({
			label: 'Playing · Modal Soul · Feather',
			tone: 'success',
			pulse: true
		});
	});

	it('formats relative timestamps and safe initials', () => {
		const now = 1_700_000_000_000;
		expect(formatRelativeTime(null, now)).toBe('Never');
		expect(formatRelativeTime(now - 30_000, now)).toBe('30s ago');
		expect(formatRelativeTime(now - 600_000, now)).toBe('10m ago');
		expect(formatRelativeTime(now - 7_200_000, now)).toBe('2h ago');
		expect(safeInitial('sergiu')).toBe('S');
		expect(safeInitial('   ')).toBe('?');
	});

	it('enforces password length and character complexity rules', () => {
		expect(validatePassword('Short1a')).toContain('at least 12 characters');
		expect(validatePassword('alllowercase12')).toContain('at least 1 uppercase letter');
		expect(validatePassword('ALLUPPERCASE12')).toContain('at least 1 lowercase letter');
		expect(validatePassword('NoDigitsHereAtAll')).toContain('at least 1 digit');
		expect(validatePassword('ValidPassword1')).toBeNull();
	});

	it('shows midnight and noon as 12 in 12-hour format', () => {
		const at = (hours: number, minutes: number) =>
			formatDateTime(new Date(2026, 10, 22, hours, minutes).getTime(), { dateFormat: 'iso', timeFormat: '12h' }).slice(11);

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
		// Construct local date/time deterministically so tests do not depend on machine TZ
		const sample = new Date(2026, 10, 22, 21, 5, 0).getTime(); // Nov 22, 2026 21:05 local
		const sameDayLater = new Date(2026, 10, 22, 23, 0, 0).getTime();
		const otherDay = new Date(2026, 10, 25, 10, 0, 0).getTime();

		expect(formatDateTime(null)).toBe('—');
		expect(formatDateTime(sample, { dateFormat: 'iso', timeFormat: '24h' })).toBe('2026-11-22 21:05');
		expect(formatDateTime(sample, { dateFormat: 'mdy', timeFormat: '12h' })).toBe('Nov 22, 2026 9:05 PM');
		expect(formatDateTime(sample, { dateFormat: 'dmy', timeFormat: '12h' })).toBe('22/11/2026 9:05 PM');

		// Start–stop playback time windows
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

		// One way to show when something happened: relative within a day, otherwise the date and the time
		const prefs = { dateFormat: 'iso', timeFormat: '24h' } as const;
		expect(formatTimestamp(null, prefs, sameDayLater)).toBe('—');
		expect(formatTimestamp(sample, prefs, sample + 30_000)).toBe('just now');
		expect(formatTimestamp(sample, prefs, sample + 12 * 60_000)).toBe('12m ago');
		expect(formatTimestamp(sample, prefs, sameDayLater)).toBe('1h ago');
		expect(formatTimestamp(sample, prefs, otherDay)).toBe('2026-11-22 21:05');
		expect(formatTimestamp(sample, { dateFormat: 'mdy', timeFormat: '12h' }, otherDay)).toBe('Nov 22, 2026 9:05 PM');
		expect(formatTimestamp(sample, { ...prefs, relativeTimestamps: false }, sameDayLater)).toBe('2026-11-22 21:05');
		// Small server-ahead skew (< 60s) shows "just now"; further in the future shows date and time
		expect(formatTimestamp(sample, prefs, sample - 5_000)).toBe('just now');
		expect(formatTimestamp(sample, prefs, sample - 60_000)).toBe('2026-11-22 21:05');
		expect(formatTimestamp(Number.POSITIVE_INFINITY, prefs, sample)).toBe('—');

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
			formatPreferencePreview(
				{ dateFormat: 'iso', timeFormat: '24h', relativeTimestamps: true },
				sample
			)
		).toBe('2026-11-22 21:05 · 5m ago');
		expect(
			formatPreferencePreview(
				{ dateFormat: 'dmy', timeFormat: '12h', relativeTimestamps: false },
				sample
			)
		).toBe('22/11/2026 9:05 PM');
	});

	it('computes API key expiration presets, status badges, and countdown labels', () => {
		const now = new Date(2026, 10, 22, 12, 0, 0).getTime(); // Nov 22, 2026 12:00 local
		const dayMs = 86_400_000;

		expect(resolveApiKeyExpiresAtMs('never', '', now)).toBeNull();
		expect(resolveApiKeyExpiresAtMs('7d', '', now)).toBe(now + 7 * dayMs);
		expect(resolveApiKeyExpiresAtMs('30d', '', now)).toBe(now + 30 * dayMs);
		expect(resolveApiKeyExpiresAtMs('90d', '', now)).toBe(now + 90 * dayMs);
		expect(resolveApiKeyExpiresAtMs('365d', '', now)).toBe(now + 365 * dayMs);

		const customFuture = resolveApiKeyExpiresAtMs('custom', '2026-12-31', now);
		expect(customFuture).toBe(new Date(2026, 11, 31, 23, 59, 59, 999).getTime());
		expect(Number.isNaN(resolveApiKeyExpiresAtMs('custom', '2026-11-20', now))).toBe(true);
		expect(Number.isNaN(resolveApiKeyExpiresAtMs('custom', 'not-a-date', now))).toBe(true);
		expect(Number.isNaN(resolveApiKeyExpiresAtMs('custom', '2026-02-30', now))).toBe(true);

		expect(getApiKeyStatus({ revokedAtMs: null, expiresAtMs: null }, now)).toBe('ACTIVE');
		expect(getApiKeyStatus({ revokedAtMs: null, expiresAtMs: now + 60_000 }, now)).toBe('ACTIVE');
		expect(getApiKeyStatus({ revokedAtMs: null, expiresAtMs: now }, now)).toBe('EXPIRED');
		expect(getApiKeyStatus({ revokedAtMs: null, expiresAtMs: now - 10_000 }, now)).toBe('EXPIRED');
		expect(getApiKeyStatus({ revokedAtMs: now - 5_000, expiresAtMs: now - 10_000 }, now)).toBe('REVOKED');

		expect(formatApiKeyExpiry(null, now)).toBe('Never expires');
		expect(formatApiKeyExpiry(now + 30 * dayMs - 50, now, { dateFormat: 'iso' })).toBe(
			'Expires 2026-12-22 (in 30d)'
		);
		expect(formatApiKeyExpiry(now + 3 * 3_600_000, now, { dateFormat: 'iso' })).toBe(
			'Expires 2026-11-22 (in 3h)'
		);
		expect(formatApiKeyExpiry(now + 20 * 60_000, now, { dateFormat: 'iso' })).toBe(
			'Expires 2026-11-22 (in 20m)'
		);
		expect(formatApiKeyExpiry(now + 15_000, now, { dateFormat: 'iso' })).toBe(
			'Expires 2026-11-22 (in <1m)'
		);
		expect(formatApiKeyExpiry(now - 2 * dayMs, now, { dateFormat: 'iso', relativeTimestamps: true })).toBe(
			'Expired 2d ago'
		);
		expect(formatApiKeyExpiry(now - 2 * dayMs, now, { dateFormat: 'iso', relativeTimestamps: false })).toBe(
			'Expired 2026-11-20'
		);
	});
});

describe('statistic percentages', () => {
	it('shows "<1%" for a share above zero but under 1%, and one decimal otherwise', () => {
		expect(formatStatPercent(0.1)).toBe('<1%');
		expect(formatStatPercent(0.99)).toBe('<1%');
		expect(formatStatPercent(1)).toBe('1.0%');
		expect(formatStatPercent(4.25)).toBe('4.3%');
		expect(formatStatPercent(0.6, 0)).toBe('<1%');
		expect(formatStatPercent(37.5, 0)).toBe('38%');
		expect(formatStatPercent(0)).toBe('0.0%');
		expect(formatStatPercent(null)).toBe('0.0%');
		expect(formatStatPercent(Number.NaN)).toBe('0.0%');
	});

	it('sizes bars in proportion to the percentage, clamped to 0–100%', () => {
		expect(statBarWidth(4.3)).toBe('4.3%');
		expect(statBarWidth(0.1)).toBe('0.1%');
		expect(statBarWidth(120)).toBe('100%');
		expect(statBarWidth(-5)).toBe('0%');
		expect(statBarWidth(undefined)).toBe('0%');
	});

	it('formats calendar ISO dates without timezone shifts and generates axis month markers', () => {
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
	});
});

describe('mediaUserLabel', () => {
	it('returns the name for a user who has access', () => {
		expect(mediaUserLabel('Alice', false)).toBe('Alice');
		expect(mediaUserLabel('Alice', undefined)).toBe('Alice');
		expect(mediaUserLabel('Alice', null)).toBe('Alice');
	});

	it('labels a user who lost access as deactivated', () => {
		expect(mediaUserLabel('Alice', true)).toBe('Alice (deactivated)');
	});
});

describe('safeInitials', () => {
	it('returns up to two uppercase initials across spaces and punctuation separators', () => {
		expect(safeInitials('Alex Kerr')).toBe('AK');
		expect(safeInitials('alex.kerr')).toBe('AK');
		expect(safeInitials('alex_kerr')).toBe('AK');
		expect(safeInitials('alex-kerr')).toBe('AK');
		expect(safeInitials('alice')).toBe('A');
		expect(safeInitials('   ')).toBe('?');
		expect(safeInitials(null)).toBe('?');
	});
});

describe('buildPaginationItems', () => {
	it('returns all pages when totalPages <= 7 and collapses larger ranges with ellipses', () => {
		expect(buildPaginationItems(1, 0)).toEqual([]);
		expect(buildPaginationItems(1, 1)).toEqual([1]);
		expect(buildPaginationItems(3, 5)).toEqual([1, 2, 3, 4, 5]);
		expect(buildPaginationItems(4, 7)).toEqual([1, 2, 3, 4, 5, 6, 7]);

		expect(buildPaginationItems(1, 32)).toEqual([1, 2, 3, 4, 5, 'ellipsis', 32]);
		expect(buildPaginationItems(4, 32)).toEqual([1, 2, 3, 4, 5, 'ellipsis', 32]);
		expect(buildPaginationItems(5, 32)).toEqual([1, 'ellipsis', 4, 5, 6, 'ellipsis', 32]);
		expect(buildPaginationItems(16, 32)).toEqual([1, 'ellipsis', 15, 16, 17, 'ellipsis', 32]);
		expect(buildPaginationItems(29, 32)).toEqual([1, 'ellipsis', 28, 29, 30, 31, 32]);
		expect(buildPaginationItems(32, 32)).toEqual([1, 'ellipsis', 28, 29, 30, 31, 32]);

		// Out-of-range page numbers clamp cleanly
		expect(buildPaginationItems(-5, 32)).toEqual([1, 2, 3, 4, 5, 'ellipsis', 32]);
		expect(buildPaginationItems(99, 32)).toEqual([1, 'ellipsis', 28, 29, 30, 31, 32]);
	});
});

describe('safeHttpUrl', () => {
	it('accepts http(s) URLs and rejects unsafe schemes, relative paths, and embedded credentials', () => {
		expect(safeHttpUrl('https://plex.example.com/web/index.html#!/server/m1/details?key=%2Flibrary%2Fmetadata%2F1')).toBe(
			'https://plex.example.com/web/index.html#!/server/m1/details?key=%2Flibrary%2Fmetadata%2F1'
		);
		expect(safeHttpUrl('  http://192.168.1.50:8096/web/#/details?id=123  ')).toBe(
			'http://192.168.1.50:8096/web/#/details?id=123'
		);
		expect(safeHttpUrl('javascript:alert(1)')).toBeNull();
		expect(safeHttpUrl('data:text/html,<script>alert(1)</script>')).toBeNull();
		expect(safeHttpUrl('ftp://files.example.com/a')).toBeNull();
		expect(safeHttpUrl('https://user:pass@plex.example.com')).toBeNull();
		expect(safeHttpUrl('/relative/path')).toBeNull();
		expect(safeHttpUrl('')).toBeNull();
		expect(safeHttpUrl(null)).toBeNull();
	});
});

describe('profile timezone formatting and calendar helpers', () => {
	it('formats timestamps and dates in an explicit profile timezone (including day rollover and fractional offsets)', () => {
		const ts = Date.UTC(2026, 10, 20, 23, 30, 0); // 2026-11-20 23:30 UTC
		expect(formatDateTime(ts, { dateFormat: 'iso', timeFormat: '24h', timeZone: 'UTC' })).toBe(
			'2026-11-20 23:30'
		);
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
		expect(
			formatApiKeyExpiry(ts, ts - 7_200_000, { dateFormat: 'iso', timeZone: 'Europe/Berlin' })
		).toBe('Expires 2026-11-21 (in 2h)');
	});

	it('resolves timezone-aware calendar date bounds, ISO dates, and short timezone labels', () => {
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

		const berlinBounds = zonedDateBoundsMs('2026-11-21', 'Europe/Berlin');
		expect(berlinBounds).toEqual({
			startOfDayMs: Date.UTC(2026, 10, 20, 23, 0, 0, 0),
			endOfDayMs: Date.UTC(2026, 10, 21, 22, 59, 59, 999)
		});
		expect(zonedDateBoundsMs('2026-02-30', 'Europe/Berlin')).toBeNull();

		const customKeyExpiry = resolveApiKeyExpiresAtMs(
			'custom',
			'2026-11-21',
			Date.UTC(2026, 10, 20, 12, 0, 0),
			'Europe/Berlin'
		);
		expect(customKeyExpiry).toBe(Date.UTC(2026, 10, 21, 22, 59, 59, 999));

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

	it('anchors fillDailyPlaySeries "today" in the specified timezone', () => {
		// 2026-11-20 23:30 UTC is already 2026-11-21 in Asia/Tokyo (UTC+9)
		const nowMs = Date.UTC(2026, 10, 20, 23, 30, 0);
		const filled = fillDailyPlaySeries(
			[{ date: '2026-11-21', playCount: 2, watchDurationSec: 3_600, media: [], users: [] }],
			'7d',
			nowMs,
			'Asia/Tokyo'
		);
		expect(filled).toHaveLength(7);
		expect(filled[0].date).toBe('2026-11-15');
		expect(filled.at(-1)?.date).toBe('2026-11-21');
	});

	it('resolves exact day bounds on midnight DST spring-forward/fall-back transitions, fractional offsets, and skipped days', () => {
		// Use immutable historical 2024 transitions so assertions remain invariant across ICU tzdata updates.
		// Africa/Cairo 2024-04-26: spring-forward 00:00 +02 -> 01:00 +03 at 2024-04-25T22:00Z (23-hour day)
		expect(zonedDateBoundsMs('2024-04-26', 'Africa/Cairo')).toEqual({
			startOfDayMs: Date.UTC(2024, 3, 25, 22, 0, 0, 0),
			endOfDayMs: Date.UTC(2024, 3, 26, 20, 59, 59, 999)
		});
		// Africa/Cairo 2024-10-31: fall-back 24:00 +03 -> 23:00 +02 at 2024-10-31T21:00Z (25-hour day)
		expect(zonedDateBoundsMs('2024-10-31', 'Africa/Cairo')).toEqual({
			startOfDayMs: Date.UTC(2024, 9, 30, 21, 0, 0, 0),
			endOfDayMs: Date.UTC(2024, 9, 31, 21, 59, 59, 999)
		});
		// America/Havana 2024-03-10: midnight spring-forward 00:00 -05 -> 01:00 -04 (23-hour day)
		expect(zonedDateBoundsMs('2024-03-10', 'America/Havana')).toEqual({
			startOfDayMs: Date.UTC(2024, 2, 10, 5, 0, 0, 0),
			endOfDayMs: Date.UTC(2024, 2, 11, 3, 59, 59, 999)
		});
		// America/Havana 2024-11-03: midnight fall-back 01:00 -04 -> 00:00 -05 (25-hour day)
		expect(zonedDateBoundsMs('2024-11-03', 'America/Havana')).toEqual({
			startOfDayMs: Date.UTC(2024, 10, 3, 4, 0, 0, 0),
			endOfDayMs: Date.UTC(2024, 10, 4, 4, 59, 59, 999)
		});
		// America/Santiago 2024-04-06: end-of-day fall-back 24:00 -03 -> 23:00 -04 (25-hour day)
		expect(zonedDateBoundsMs('2024-04-06', 'America/Santiago')).toEqual({
			startOfDayMs: Date.UTC(2024, 3, 6, 3, 0, 0, 0),
			endOfDayMs: Date.UTC(2024, 3, 7, 3, 59, 59, 999)
		});
		// Asia/Kathmandu (+05:45 fractional offset)
		expect(zonedDateBoundsMs('2024-11-21', 'Asia/Kathmandu')).toEqual({
			startOfDayMs: Date.UTC(2024, 10, 20, 18, 15, 0, 0),
			endOfDayMs: Date.UTC(2024, 10, 21, 18, 14, 59, 999)
		});
		// Pacific/Apia skipped 2011-12-30 across the International Date Line
		expect(zonedDateBoundsMs('2011-12-30', 'Pacific/Apia')).toBeNull();
		// Browser-local fallback uses next-day midnight minus 1ms
		const localBounds = zonedDateBoundsMs('2024-11-21', null);
		expect(localBounds).toEqual({
			startOfDayMs: new Date(2024, 10, 21, 0, 0, 0, 0).getTime(),
			endOfDayMs: new Date(2024, 10, 22, 0, 0, 0, 0).getTime() - 1
		});
	});

	it('falls back to browser-local short label when formatTimeZoneShortLabel receives an invalid timezone', () => {
		const ts = Date.UTC(2026, 10, 20, 14, 30, 0);
		expect(formatTimeZoneShortLabel('Mars/Olympus', ts)).toBe(formatTimeZoneShortLabel(null, ts));
	});

	it('does not permanently poison timezone formatter caches after a transient Intl failure', () => {
		const ts = Date.UTC(2026, 10, 30, 23, 30, 0); // Dec 1 08:30 in Pacific/Auckland (+13)
		const spy = vi.spyOn(Intl, 'DateTimeFormat').mockImplementationOnce(function () {
			throw new RangeError('transient Intl failure');
		} as unknown as typeof Intl.DateTimeFormat);
		try {
			// Transient failure falls back safely without poisoning the cache
			expect(formatIsoDateInTimeZone(ts, 'Pacific/Auckland')).toMatch(/^\d{4}-\d{2}-\d{2}$/);
		} finally {
			spy.mockRestore();
		}
		// Subsequent call resolves Pacific/Auckland cleanly (2026-12-01)
		expect(formatIsoDateInTimeZone(ts, 'Pacific/Auckland')).toBe('2026-12-01');
	});
});

describe('dateFormatPlaceholder and parseCalendarDateInput', () => {
	it('returns placeholders matching each date format preference', () => {
		expect(dateFormatPlaceholder('iso')).toBe('YYYY-MM-DD');
		expect(dateFormatPlaceholder('mdy')).toBe('MMM D, YYYY');
		expect(dateFormatPlaceholder('dmy')).toBe('DD/MM/YYYY');
	});

	it('parses ISO, DMY, and MDY user inputs with strict and lenient rules', () => {
		// ISO
		expect(parseCalendarDateInput('2026-10-15', 'iso')).toBe('2026-10-15');
		expect(parseCalendarDateInput('2026-10-15', 'iso', { strict: true })).toBe('2026-10-15');
		expect(parseCalendarDateInput('2026-1-5', 'iso')).toBe('2026-01-05');
		expect(parseCalendarDateInput('2026-1-5', 'iso', { strict: true })).toBeNull();
		expect(parseCalendarDateInput('2026-02-30', 'iso')).toBeNull();

		// DMY
		expect(parseCalendarDateInput('15/10/2026', 'dmy', { strict: true })).toBe('2026-10-15');
		expect(parseCalendarDateInput('5/10/2026', 'dmy', { strict: true })).toBeNull();
		expect(parseCalendarDateInput('5/10/2026', 'dmy')).toBe('2026-10-05');
		expect(parseCalendarDateInput('15-10-2026', 'dmy')).toBe('2026-10-15');
		expect(parseCalendarDateInput('15.10.2026', 'dmy')).toBe('2026-10-15');
		expect(parseCalendarDateInput('2026-10-15', 'dmy', { strict: true })).toBe('2026-10-15');
		expect(parseCalendarDateInput('31/04/2026', 'dmy')).toBeNull();

		// MDY (named + numeric US)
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

	it('sorts active streams by triage urgency in attention mode and chronologically in started mode', () => {
		const mk = (
			id: string,
			startedAtMs: number,
			state: string,
			technical: {
				streamDecision: string;
				hwTranscode?: boolean;
				throttled?: boolean;
				transcodeSpeed?: number | null;
			}
		) => ({
			id,
			state,
			startedAtMs,
			media: { mediaType: 'movie' },
			technical: {
				hwTranscode: false,
				throttled: false,
				...technical
			}
		});

		const paused = mk('paused', 100, 'paused', { streamDecision: 'direct_play' });
		const directPlay = mk('dp', 200, 'playing', { streamDecision: 'direct_play' });
		const hwTranscode = mk('hw', 300, 'playing', { streamDecision: 'transcode', hwTranscode: true, transcodeSpeed: 2.1 });
		const swTranscode = mk('sw', 400, 'playing', { streamDecision: 'transcode', hwTranscode: false, transcodeSpeed: 1.4 });
		const slowTranscode = mk('slow', 500, 'playing', { streamDecision: 'transcode', hwTranscode: true, transcodeSpeed: 0.7 });
		const buffering = mk('buf', 600, 'buffering', { streamDecision: 'direct_play' });

		expect(streamAttentionRank(buffering)).toBe(0);
		expect(streamAttentionRank(slowTranscode)).toBe(1);
		expect(streamAttentionRank(swTranscode)).toBe(2);
		expect(streamAttentionRank(hwTranscode)).toBe(2);
		expect(streamAttentionRank(directPlay)).toBe(2);
		expect(streamAttentionRank(paused)).toBe(3);

		const input = [paused, directPlay, hwTranscode, swTranscode, slowTranscode, buffering];
		expect(sortActiveStreams(input, 'attention').map((s) => s.id)).toEqual([
			'buf',
			'slow',
			'dp',
			'hw',
			'sw',
			'paused'
		]);
		expect(sortActiveStreams(input, 'started').map((s) => s.id)).toEqual([
			'paused',
			'dp',
			'hw',
			'sw',
			'slow',
			'buf'
		]);

		// Tie-break order keeps a resumed healthy transcode at the end of playing streams instead of jumping back ahead of direct play
		const a = mk('a', 100, 'playing', { streamDecision: 'transcode', hwTranscode: true, transcodeSpeed: 12.5 });
		const b = mk('b', 200, 'playing', { streamDecision: 'direct_play' });
		const resumedOrder = new Map([['a', 201]]);
		expect(sortActiveStreams([a, b], 'attention', resumedOrder, (s) => s.id).map((s) => s.id)).toEqual(['b', 'a']);
		expect(sortActiveStreams([a, b], 'started', resumedOrder, (s) => s.id).map((s) => s.id)).toEqual(['a', 'b']);
	});

	it('formats player network labels for IPv4, full/compressed/scoped IPv6, and missing fields', () => {
		expect(formatPlayerNetwork({ location: 'lan', ipAddress: '192.168.1.50' })).toBe('LAN · 192.168.1.50');
		expect(
			formatPlayerNetwork({
				location: 'wan',
				ipAddress: '2001:0db8:85a3:0000:0000:8a2e:0370:7334'
			})
		).toBe('WAN · 2001:0db8:85a3:0000:0000:8a2e:0370:7334');
		expect(formatPlayerNetwork({ location: 'lan', ipAddress: 'fe80::1ff:fe23:4567:890a%eth0' })).toBe(
			'LAN · fe80::1ff:fe23:4567:890a%eth0'
		);
		expect(formatPlayerNetwork({ location: null, ipAddress: '::1' })).toBe('::1');
		expect(formatPlayerNetwork({ location: 'wan', ipAddress: null })).toBe('WAN');
		expect(formatPlayerNetwork({})).toBe('—');
	});

	it('formats Live TV titles, active badges, historical completion eligibility, and elapsed watching timers', () => {
		expect(isLiveTvMedia('live_tv')).toBe(true);
		expect(isLiveTvMedia('LIVE_TV')).toBe(true);
		expect(isLiveTvMedia('movie')).toBe(false);
		expect(isTrackMedia('track')).toBe(true);
		expect(hasHistoricalCompletion('live_tv')).toBe(false);
		expect(hasHistoricalCompletion('movie')).toBe(true);

		expect(formatMediaTitle({ mediaType: 'live_tv', title: 'SportsCenter', grandparentTitle: 'ESPN HD' })).toEqual({
			primary: 'ESPN HD',
			secondary: 'SportsCenter'
		});
		expect(formatMediaTitle({ mediaType: 'live_tv', title: 'ESPN HD', grandparentTitle: 'ESPN HD' })).toEqual({
			primary: 'ESPN HD',
			secondary: 'Live TV'
		});
		expect(formatMediaTitle({ mediaType: 'live_tv', title: 'BBC News', grandparentTitle: null })).toEqual({
			primary: 'BBC News',
			secondary: 'Live TV'
		});

		const badge = formatActiveStreamBadge({
			state: 'playing',
			serverName: 'Dispatcharr',
			media: {
				ratingKey: 'ch-1',
				mediaType: 'live_tv',
				title: 'SportsCenter',
				grandparentTitle: 'ESPN HD',
				durationMs: 0
			}
		});
		expect(badge.label).toBe('Live · ESPN HD · SportsCenter');
		expect(badge.tone).toBe('accent');
		expect(badge.pulse).toBe(true);

		const now = 1_750_000_000_000;
		expect(formatElapsedWatching(null, now)).toBeNull();
		expect(formatElapsedWatching(now - 30_000, now)).toBe('Watching < 1m');
		expect(formatElapsedWatching(now - 14 * 60_000, now)).toBe('Watching 14m');
		expect(formatElapsedWatching(now - 120 * 60_000, now)).toBe('Watching 2h');
		expect(formatElapsedWatching(now - 95 * 60_000, now)).toBe('Watching 1h 35m');
	});

	it('deduplicates redundant client app prefixes from viewer player suffixes', () => {
		expect(formatViewerPlayerSuffix('TiviMate', 'TiviMate (192.168.1.42) · Android TV')).toBe(
			'192.168.1.42 · Android TV'
		);
		expect(formatViewerPlayerSuffix('VLC', 'VLC (203.0.113.19)')).toBe('203.0.113.19');
		expect(formatViewerPlayerSuffix('TiviMate', 'TiviMate · Android TV')).toBe('Android TV');
		expect(formatViewerPlayerSuffix('TiviMate', 'TiviMate')).toBeNull();
		expect(formatViewerPlayerSuffix('Alice', "Alice's iPad · iOS")).toBe("Alice's iPad · iOS");
		expect(formatViewerPlayerSuffix('Alice', 'Apple TV · tvOS')).toBe('Apple TV · tvOS');
		expect(formatViewerPlayerSuffix(null, 'Infuse (192.168.1.88)')).toBe('Infuse (192.168.1.88)');
	});
});
