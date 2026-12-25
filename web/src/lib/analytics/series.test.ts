import { describe, expect, it } from 'vitest';
import { fillDailyPlaySeries } from './series';

describe('fillDailyPlaySeries', () => {
	it('fills zero-play days across 7d, 30d, 90d, and all ranges', () => {
		const nowMs = Date.UTC(2026, 10, 20, 12, 0, 0);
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

	it('fills zero-play coarse week and month buckets', () => {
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
	});

	it('anchors "today" in the specified timezone', () => {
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
});
