import { describe, expect, it } from 'vitest';
import type {
	BundleStorageRoiSummaryResponse,
	LibraryStorageRoiResponse,
	SectionStorageRoiSummaryResponse
} from '$api/types';
import {
	buildStorageActivitySlices,
	filterLibraryStorageRoi,
	formatRoiActivePercent,
	formatRoiWatchTime,
	formatStorageActivitySubtitle,
	formatStorageRoiWindowLabel,
	formatWatchHoursPerTiB,
	sortStorageRoiRows,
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

	it('filters out zero-size sections from LibraryStorageRoiResponse and recomputes aggregate KPIs', () => {
		const tib = 1_099_511_627_776;
		const fullRoi: LibraryStorageRoiResponse = {
			range: '90d',
			totalSizeBytes: tib,
			itemCount: 150,
			watchDurationSec: 54_000, // 15h total (10h sized + 5h zero-size STRM)
			playCount: 30,
			watchHoursPerTiB: 15,
			activeSizeBytes: tib * 0.5,
			archiveSizeBytes: tib * 0.25,
			neverPlayedSizeBytes: tib * 0.25,
			dormantSizeBytes: tib * 0.5,
			activePercent: 50,
			archivePercent: 25,
			neverPlayedPercent: 25,
			sections: [
				makeRow('1', 'Movies', {
					itemCount: 100,
					totalSizeBytes: tib,
					watchDurationSec: 36_000, // 10h
					playCount: 20,
					watchHoursPerTiB: 10,
					activeSizeBytes: tib * 0.5,
					archiveSizeBytes: tib * 0.25,
					neverPlayedSizeBytes: tib * 0.25,
					dormantSizeBytes: tib * 0.5,
					activePercent: 50,
					archivePercent: 25,
					neverPlayedPercent: 25
				}),
				makeRow('2', 'Virtual STRM', {
					itemCount: 50,
					totalSizeBytes: 0,
					watchDurationSec: 18_000, // 5h
					playCount: 10,
					watchHoursPerTiB: null,
					activeSizeBytes: 0,
					archiveSizeBytes: 0,
					neverPlayedSizeBytes: 0,
					dormantSizeBytes: 0,
					activePercent: null,
					archivePercent: null,
					neverPlayedPercent: null
				})
			],
			qualityTiers: [
				{
					tier: '4K',
					itemCount: 100,
					sizeBytes: tib,
					sizeSharePercent: 100,
					watchDurationSec: 36_000,
					watchSharePercent: 100,
					playCount: 20,
					watchHoursPerTiB: 10,
					activeSizeBytes: tib * 0.5,
					archiveSizeBytes: tib * 0.25,
					neverPlayedSizeBytes: tib * 0.25,
					dormantSizeBytes: tib * 0.5,
					activePercent: 50,
					archivePercent: 25,
					neverPlayedPercent: 25,
					directVideoPlayCount: 20,
					videoTranscodePlayCount: 0,
					downscaledPlayCount: 0,
					videoTranscodePercent: 0,
					downscaledPercent: 0
				},
				{
					tier: 'Unknown',
					itemCount: 50,
					sizeBytes: 0,
					sizeSharePercent: 0,
					watchDurationSec: 18_000,
					watchSharePercent: 0,
					playCount: 10,
					watchHoursPerTiB: null,
					activeSizeBytes: 0,
					archiveSizeBytes: 0,
					neverPlayedSizeBytes: 0,
					dormantSizeBytes: 0,
					activePercent: null,
					archivePercent: null,
					neverPlayedPercent: null,
					directVideoPlayCount: 10,
					videoTranscodePlayCount: 0,
					downscaledPlayCount: 0,
					videoTranscodePercent: 0,
					downscaledPercent: 0
				}
			]
		};

		// Disabled by default -> returns exact reference untouched
		expect(filterLibraryStorageRoi(fullRoi, false)).toBe(fullRoi);

		// Enabled -> drops zero-size section and recomputes totals and ratios
		const filtered = filterLibraryStorageRoi(fullRoi, true);
		expect(filtered.sections.map((s) => s.title)).toEqual(['Movies']);
		expect(filtered.totalSizeBytes).toBe(tib);
		expect(filtered.itemCount).toBe(100);
		expect(filtered.watchDurationSec).toBe(36_000);
		expect(filtered.playCount).toBe(20);
		expect(filtered.watchHoursPerTiB).toBe(10);
		expect(filtered.activePercent).toBe(50);
		expect(filtered.archivePercent).toBe(25);
		expect(filtered.neverPlayedPercent).toBe(25);
		expect(filtered.qualityTiers.map((t) => t.tier)).toEqual(['4K']);

		// All sections excluded -> returns null ratios and empty sections/tiers
		const allExcluded = filterLibraryStorageRoi(fullRoi, true, new Set(['srv-1:1', 'srv-1:2']));
		expect(allExcluded.sections).toEqual([]);
		expect(allExcluded.totalSizeBytes).toBe(0);
		expect(allExcluded.watchHoursPerTiB).toBeNull();
		expect(allExcluded.activePercent).toBeNull();
		expect(allExcluded.qualityTiers).toEqual([]);
	});

	it('sorts mixed bundle and section ROI rows and preserves non-zero bundles in filterLibraryStorageRoi', () => {
		const tib = 1_099_511_627_776;
		const bundle: BundleStorageRoiSummaryResponse = {
			bundleId: 'b-1',
			name: 'Shared Movies',
			sectionType: 'movie',
			members: [
				{
					serverId: 'srv-plex',
					serverName: 'Home Plex',
					serverType: 'plex',
					sectionKey: '1',
					title: 'Movies'
				},
				{
					serverId: 'srv-jf',
					serverName: 'Studio Jellyfin',
					serverType: 'jellyfin',
					sectionKey: '1',
					title: 'Movies'
				}
			],
			itemCount: 80,
			totalSizeBytes: tib,
			watchDurationSec: 72_000,
			playCount: 14,
			watchHoursPerTiB: 20,
			activeSizeBytes: tib * 0.6,
			archiveSizeBytes: tib * 0.2,
			neverPlayedSizeBytes: tib * 0.2,
			dormantSizeBytes: tib * 0.4,
			activePercent: 60,
			archivePercent: 20,
			neverPlayedPercent: 20
		};
		const emptyBundle: BundleStorageRoiSummaryResponse = {
			...bundle,
			bundleId: 'b-empty',
			name: 'Empty Bundle',
			totalSizeBytes: 0,
			watchDurationSec: 0,
			playCount: 0,
			watchHoursPerTiB: null,
			activeSizeBytes: 0,
			archiveSizeBytes: 0,
			neverPlayedSizeBytes: 0,
			dormantSizeBytes: 0,
			activePercent: null,
			archivePercent: null,
			neverPlayedPercent: null
		};
		const standalone = makeRow('2', 'Anime', {
			totalSizeBytes: tib * 0.5,
			watchDurationSec: 54_000,
			playCount: 10,
			watchHoursPerTiB: 30,
			activeSizeBytes: tib * 0.4,
			archiveSizeBytes: 0,
			neverPlayedSizeBytes: tib * 0.1,
			dormantSizeBytes: tib * 0.1,
			activePercent: 80,
			archivePercent: 0,
			neverPlayedPercent: 20
		});

		expect(sortStorageRoiRows([standalone], [bundle, emptyBundle], 'roi', 'desc').map((r) => r.title)).toEqual([
			'Anime',
			'Shared Movies',
			'Empty Bundle'
		]);
		expect(sortStorageRoiRows([standalone], [bundle, emptyBundle], 'size', 'desc').map((r) => r.title)).toEqual([
			'Shared Movies',
			'Anime',
			'Empty Bundle'
		]);

		const roiWithBundles: LibraryStorageRoiResponse = {
			range: '90d',
			totalSizeBytes: tib * 1.5,
			itemCount: 90,
			watchDurationSec: 126_000,
			playCount: 24,
			watchHoursPerTiB: 23.33,
			activeSizeBytes: tib,
			archiveSizeBytes: tib * 0.2,
			neverPlayedSizeBytes: tib * 0.3,
			dormantSizeBytes: tib * 0.5,
			activePercent: 66.7,
			archivePercent: 13.3,
			neverPlayedPercent: 20,
			sections: [standalone],
			bundles: [bundle, emptyBundle],
			qualityTiers: []
		};
		const filtered = filterLibraryStorageRoi(roiWithBundles, true);
		expect(filtered.bundles?.map((b) => b.bundleId)).toEqual(['b-1']);
		expect(filtered.sections.map((s) => s.title)).toEqual(['Anime']);
		expect(filtered.totalSizeBytes).toBe(tib * 1.5);
		expect(filtered.playCount).toBe(24);
	});
});
