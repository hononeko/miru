import { describe, expect, it } from 'vitest';
import type { RequestFunnelStagesDto } from '$api/types';
import {
	bucketBarColorClass,
	buildFunnelSteps,
	formatFunnelDuration,
	formatFunnelPercent,
	formatFunnelRangeLabel
} from './requestFunnel';

describe('requestFunnel helpers', () => {
	it('formats durations cleanly across seconds, minutes, hours, and days', () => {
		expect(formatFunnelDuration(null)).toBe('—');
		expect(formatFunnelDuration(undefined)).toBe('—');
		expect(formatFunnelDuration(-5)).toBe('—');
		expect(formatFunnelDuration(0)).toBe('< 1m');
		expect(formatFunnelDuration(45)).toBe('< 1m');
		expect(formatFunnelDuration(1800)).toBe('30m');
		expect(formatFunnelDuration(3600)).toBe('1h');
		expect(formatFunnelDuration(4 * 3600 + 15 * 60)).toBe('4h 15m');
		expect(formatFunnelDuration(2 * 86400)).toBe('2d');
		expect(formatFunnelDuration(3 * 86400 + 6 * 3600)).toBe('3d 6h');
		expect(formatFunnelDuration(14 * 86400 + 12 * 3600)).toBe('14d');
	});

	it('formats percentages honestly without trailing .0 noise', () => {
		expect(formatFunnelPercent(null)).toBe('—');
		expect(formatFunnelPercent(0)).toBe('0%');
		expect(formatFunnelPercent(0.4)).toBe('<1%');
		expect(formatFunnelPercent(62.5)).toBe('62.5%');
		expect(formatFunnelPercent(100)).toBe('100%');
	});

	it('builds monotonic funnel steps for both anyone and requester scopes', () => {
		const stages: RequestFunnelStagesDto = {
			requestedCount: 10,
			availableCount: 8,
			startedByAnyoneCount: 6,
			completedByAnyoneCount: 4,
			startedByRequesterCount: 5,
			completedByRequesterCount: 3,
			availableRatePercent: 80,
			watchedByAnyoneRatePercent: 75,
			completedByAnyoneRatePercent: 50,
			watchedByRequesterRatePercent: 62.5,
			completedByRequesterRatePercent: 37.5
		};

		const anyoneSteps = buildFunnelSteps(stages, 'anyone');
		expect(anyoneSteps.map((s) => [s.key, s.count, s.rateText])).toEqual([
			['requested', 10, null],
			['available', 8, '80% of requested'],
			['started', 6, '75% of available'],
			['completed', 4, '50% of available']
		]);

		const reqSteps = buildFunnelSteps(stages, 'requester');
		expect(reqSteps.map((s) => [s.key, s.count, s.rateText])).toEqual([
			['requested', 10, null],
			['available', 8, '80% of requested'],
			['started', 5, '62.5% of available'],
			['completed', 3, '37.5% of available']
		]);
	});

	it('maps range labels and non-status bucket colors', () => {
		expect(formatFunnelRangeLabel('30d')).toBe('Last 30 days');
		expect(formatFunnelRangeLabel('90d')).toBe('Last 90 days');
		expect(formatFunnelRangeLabel('365d')).toBe('Last 365 days');
		expect(formatFunnelRangeLabel('all')).toBe('All time');

		expect(bucketBarColorClass('under_24h')).toBe('bg-chart-2');
		expect(bucketBarColorClass('1_to_7d')).toBe('bg-chart-1');
		expect(bucketBarColorClass('8_to_30d')).toBe('bg-chart-3');
		expect(bucketBarColorClass('over_30d')).toBe('bg-chart-4');
		expect(bucketBarColorClass('never_watched')).toContain('bg-fg-muted');
	});
});
