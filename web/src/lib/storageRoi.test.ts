import { describe, expect, it } from 'vitest';
import type { SectionStorageRoiSummaryResponse } from '$api/types';
import {
	buildStorageActivitySlices,
	formatRoiActivePercent,
	formatRoiWatchTime,
	formatStorageActivitySubtitle,
	formatStorageRoiWindowLabel,
	formatWatchHoursPerTiB,
	sortStorageRoiSections
} from './storageRoi';

function makeRow(
	sectionKey: string,
	title: string,
	overrides: Partial<SectionStorageRoiSummaryResponse> = {}
): SectionStorageRoiSummaryResponse {
	return {
		serverId: 'srv-1',
		sectionKey,
		title,
		sectionType: 'movie',
		itemCount: 10,
		totalSizeBytes: 100_000_000_000,
		watchDurationSec: 36_000,
		playCount: 5,
		watchHoursPerTiB: 12.5,
		activeSizeBytes: 40_000_000_000,
		archiveSizeBytes: 20_000_000_000,
		neverPlayedSizeBytes: 40_000_000_000,
		dormantSizeBytes: 60_000_000_000,
		activePercent: 40,
		archivePercent: 20,
		neverPlayedPercent: 40,
		...overrides
	};
}

describe('storageRoi helpers', () => {
	it('formats watch hours per TiB truthfully for null, zero, sub-0.1, decimal, and large values', () => {
		expect(formatWatchHoursPerTiB(null)).toBe('—');
		expect(formatWatchHoursPerTiB(undefined)).toBe('—');
		expect(formatWatchHoursPerTiB(Number.NaN)).toBe('—');
		expect(formatWatchHoursPerTiB(-1)).toBe('—');
		expect(formatWatchHoursPerTiB(0)).toBe('0 hrs/TiB');
		expect(formatWatchHoursPerTiB(0.04)).toBe('<0.1 hrs/TiB');
		expect(formatWatchHoursPerTiB(12.34)).toBe('12.3 hrs/TiB');
		expect(formatWatchHoursPerTiB(1245.6)).toBe('1,246 hrs/TiB');
	});

	it('formats active percent, watch time, and window labels', () => {
		expect(formatRoiActivePercent(null)).toBe('—');
		expect(formatRoiActivePercent(undefined)).toBe('—');
		expect(formatRoiActivePercent(0)).toBe('0%');
		expect(formatRoiActivePercent(0.4)).toBe('<1%');
		expect(formatRoiActivePercent(64.2)).toBe('64%');

		expect(formatRoiWatchTime(null)).toBe('—');
		expect(formatRoiWatchTime(0)).toBe('—');
		expect(formatRoiWatchTime(5400)).toBe('1h 30m');

		expect(formatStorageRoiWindowLabel('30d')).toBe('Last 30 days');
		expect(formatStorageRoiWindowLabel('90d')).toBe('Last 90 days');
		expect(formatStorageRoiWindowLabel('365d')).toBe('Last 365 days');
		expect(formatStorageRoiWindowLabel('all')).toBe('All time');
	});

	it('sorts sections across every column and keeps null metrics at the bottom', () => {
		const rows = [
			makeRow('1', 'Movies', {
				totalSizeBytes: 500,
				watchDurationSec: 7200,
				watchHoursPerTiB: 15,
				activePercent: 30,
				neverPlayedPercent: 55
			}),
			makeRow('2', 'Anime', {
				totalSizeBytes: 200,
				watchDurationSec: 18_000,
				watchHoursPerTiB: 45,
				activePercent: 80,
				neverPlayedPercent: 10
			}),
			makeRow('3', 'Empty', {
				totalSizeBytes: 0,
				watchDurationSec: 0,
				watchHoursPerTiB: null,
				activePercent: null,
				neverPlayedPercent: null
			})
		];

		expect(sortStorageRoiSections(rows, 'title', 'asc').map((r) => r.title)).toEqual(['Anime', 'Empty', 'Movies']);
		expect(sortStorageRoiSections(rows, 'size', 'desc').map((r) => r.title)).toEqual(['Movies', 'Anime', 'Empty']);
		expect(sortStorageRoiSections(rows, 'watch', 'desc').map((r) => r.title)).toEqual(['Anime', 'Movies', 'Empty']);
		expect(sortStorageRoiSections(rows, 'roi', 'desc').map((r) => r.title)).toEqual(['Anime', 'Movies', 'Empty']);
		expect(sortStorageRoiSections(rows, 'roi', 'asc').map((r) => r.title)).toEqual(['Movies', 'Anime', 'Empty']);
		expect(sortStorageRoiSections(rows, 'active', 'desc').map((r) => r.title)).toEqual(['Anime', 'Movies', 'Empty']);
		expect(sortStorageRoiSections(rows, 'active', 'asc').map((r) => r.title)).toEqual(['Movies', 'Anime', 'Empty']);
		expect(sortStorageRoiSections(rows, 'neverPlayed', 'desc').map((r) => r.title)).toEqual(['Movies', 'Anime', 'Empty']);
		expect(sortStorageRoiSections(rows, 'neverPlayed', 'asc').map((r) => r.title)).toEqual(['Anime', 'Movies', 'Empty']);
	});

	it('builds 3-segment activity slices and subtitles for active, archive, and never-played storage', () => {
		expect(
			buildStorageActivitySlices({
				totalSizeBytes: 0,
				activeSizeBytes: 0,
				archiveSizeBytes: 0,
				neverPlayedSizeBytes: 0
			})
		).toEqual([]);
		expect(
			formatStorageActivitySubtitle({
				totalSizeBytes: 0,
				activeSizeBytes: 0,
				archiveSizeBytes: 0,
				neverPlayedSizeBytes: 0
			})
		).toBe('No cached media footprint yet');

		const gib = 1024 ** 3;
		const slices = buildStorageActivitySlices({
			totalSizeBytes: 100 * gib,
			activeSizeBytes: 25 * gib,
			archiveSizeBytes: 15 * gib,
			neverPlayedSizeBytes: 60 * gib
		});
		expect(slices.map((s) => [s.key, s.percent])).toEqual([
			['active', 25],
			['archive', 15],
			['neverPlayed', 60]
		]);
		expect(
			formatStorageActivitySubtitle({
				totalSizeBytes: 100 * gib,
				activeSizeBytes: 25 * gib,
				archiveSizeBytes: 15 * gib,
				neverPlayedSizeBytes: 60 * gib
			})
		).toBe('25.0 GB active · 15.0 GB archive · 60.0 GB never played');
		expect(
			formatStorageActivitySubtitle({
				totalSizeBytes: 100 * gib,
				activeSizeBytes: 40 * gib,
				archiveSizeBytes: 0,
				neverPlayedSizeBytes: 60 * gib
			})
		).toBe('40.0 GB watched · 60.0 GB never played');
	});
});
