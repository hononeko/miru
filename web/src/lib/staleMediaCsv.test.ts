import { describe, expect, it } from 'vitest';
import type { StaleMediaItemResponse } from '$api/types';
import {
	buildStaleMediaCsv,
	escapeCsvCell,
	formatStaleDisplayTitle,
	resolveStaleServerInfo,
	sortStaleMediaItems,
	staleMediaCsvFilename
} from './staleMediaCsv';

function makeStaleItem(overrides: Partial<StaleMediaItemResponse> = {}): StaleMediaItemResponse {
	return {
		ratingKey: 'rk-1',
		sectionKey: '1',
		mediaType: 'movie',
		title: 'Akira',
		addedAtMs: Date.UTC(2025, 0, 10, 12, 0, 0),
		playCount: 0,
		fileSizeBytes: 5_368_709_120,
		...overrides
	};
}

describe('staleMediaCsv helpers', () => {
	it('resolves server name with item -> fallback -> serverId -> Unknown precedence', () => {
		expect(
			resolveStaleServerInfo(
				{ serverId: 'srv-1', serverName: 'Home Plex', serverType: 'plex' },
				{ serverId: 'srv-2', serverName: 'Fallback', serverType: 'jellyfin' }
			)
		).toEqual({ id: 'srv-1', name: 'Home Plex', type: 'plex' });

		expect(
			resolveStaleServerInfo(
				{ serverId: 'srv-1' },
				{ serverId: 'srv-1', serverName: 'Studio Jellyfin', serverType: 'jellyfin' }
			)
		).toEqual({ id: 'srv-1', name: 'Studio Jellyfin', type: 'jellyfin' });

		expect(resolveStaleServerInfo({ serverId: 'srv-1' })).toEqual({
			id: 'srv-1',
			name: 'srv-1',
			type: null
		});

		expect(resolveStaleServerInfo({}, {})).toEqual({
			id: null,
			name: 'Unknown',
			type: null
		});
	});

	it('sorts stale items cleanly across title, server, size, added, and last_played', () => {
		const items: StaleMediaItemResponse[] = [
			makeStaleItem({
				ratingKey: 'rk-b',
				title: 'Blade Runner',
				serverName: 'Studio Jellyfin',
				fileSizeBytes: 8_000,
				addedAtMs: 3_000,
				lastPlayedAtMs: 20_000
			}),
			makeStaleItem({
				ratingKey: 'rk-a',
				title: 'Akira',
				serverName: 'Home Plex',
				fileSizeBytes: 2_000,
				addedAtMs: 1_000,
				lastPlayedAtMs: null
			}),
			makeStaleItem({
				ratingKey: 'rk-c',
				title: 'Half Loop',
				grandparentTitle: 'Severance',
				serverName: 'Home Plex',
				fileSizeBytes: 5_000,
				addedAtMs: 2_000,
				lastPlayedAtMs: 10_000
			})
		];

		expect(formatStaleDisplayTitle(items[2])).toBe('Severance · Half Loop');
		expect(sortStaleMediaItems(items, 'title', 'asc').map((i) => i.ratingKey)).toEqual(['rk-a', 'rk-b', 'rk-c']);
		expect(sortStaleMediaItems(items, 'title', 'desc').map((i) => i.ratingKey)).toEqual(['rk-c', 'rk-b', 'rk-a']);

		expect(sortStaleMediaItems(items, 'server', 'asc').map((i) => i.ratingKey)).toEqual(['rk-a', 'rk-c', 'rk-b']);
		expect(sortStaleMediaItems(items, 'server', 'desc').map((i) => i.ratingKey)).toEqual(['rk-b', 'rk-c', 'rk-a']);

		expect(sortStaleMediaItems(items, 'size', 'desc').map((i) => i.ratingKey)).toEqual(['rk-b', 'rk-c', 'rk-a']);
		expect(sortStaleMediaItems(items, 'size', 'asc').map((i) => i.ratingKey)).toEqual(['rk-a', 'rk-c', 'rk-b']);

		expect(sortStaleMediaItems(items, 'added', 'asc').map((i) => i.ratingKey)).toEqual(['rk-a', 'rk-c', 'rk-b']);
		expect(sortStaleMediaItems(items, 'added', 'desc').map((i) => i.ratingKey)).toEqual(['rk-b', 'rk-c', 'rk-a']);

		// Never-played (null) sorts first on asc (stalest) and last on desc (most recently played)
		expect(sortStaleMediaItems(items, 'last_played', 'asc').map((i) => i.ratingKey)).toEqual(['rk-a', 'rk-c', 'rk-b']);
		expect(sortStaleMediaItems(items, 'last_played', 'desc').map((i) => i.ratingKey)).toEqual(['rk-b', 'rk-c', 'rk-a']);
	});

	it('escapes RFC 4180 CSV cells and neutralizes formula prefixes', () => {
		expect(escapeCsvCell(null)).toBe('');
		expect(escapeCsvCell(42)).toBe('42');
		expect(escapeCsvCell('Plain title')).toBe('Plain title');
		expect(escapeCsvCell('Title, "Quoted"')).toBe('"Title, ""Quoted"""');
		expect(escapeCsvCell('Line 1\nLine 2')).toBe('"Line 1\nLine 2"');
		expect(escapeCsvCell('=SUM(A1:A5)')).toBe("'=SUM(A1:A5)");
		expect(escapeCsvCell('+1+2')).toBe("'+1+2");
		expect(escapeCsvCell('@evil,cell')).toBe('"\'@evil,cell"');
		expect(escapeCsvCell('  =HYPERLINK("http://evil")')).toBe('"\'  =HYPERLINK(""http://evil"")"');
		expect(escapeCsvCell('\n=1+1')).toBe('"\'\n=1+1"');
		expect(escapeCsvCell('\t-2+3')).toBe("'\t-2+3");
	});

	it('builds RFC 4180 CSV with server named per row and Never for unplayed items', () => {
		const csv = buildStaleMediaCsv(
			[
				makeStaleItem({
					ratingKey: '101',
					title: 'Spirited Away, Remastered',
					year: 2001,
					serverId: 'srv-plex',
					serverName: 'Home Plex',
					serverType: 'plex',
					fileSizeBytes: 1_073_741_824,
					videoResolution: '4k',
					videoCodec: 'hevc',
					addedAtMs: Date.UTC(2025, 0, 10, 12, 0, 0),
					lastPlayedAtMs: null,
					playCount: 0
				}),
				makeStaleItem({
					ratingKey: '203',
					mediaType: 'episode',
					title: 'Half Loop',
					grandparentTitle: 'Severance',
					year: 2022,
					fileSizeBytes: 2_147_483_648,
					addedAtMs: Date.UTC(2025, 1, 1, 8, 30, 0),
					lastPlayedAtMs: Date.UTC(2025, 2, 15, 20, 0, 0),
					playCount: 2
				}),
				makeStaleItem({
					ratingKey: '309',
					mediaType: 'track',
					title: 'Feather',
					parentTitle: 'Modal Soul',
					grandparentTitle: 'Nujabes',
					year: 2005,
					audioCodec: 'flac',
					fileSizeBytes: 20_971_520,
					addedAtMs: Date.UTC(2025, 2, 1, 10, 0, 0),
					lastPlayedAtMs: null,
					playCount: 0
				})
			],
			{ serverId: 'srv-jf', serverName: 'Studio Jellyfin', serverType: 'jellyfin' }
		);

		const lines = csv.split('\r\n');
		expect(lines[0]).toBe(
			'Title,Series / Artist,Album,Year,Type,Server,Server Type,Size Bytes,Size,Resolution,Video Codec,Audio Codec,Added,Last Played,Play Count,Rating Key'
		);
		expect(lines[1]).toBe(
			'"Spirited Away, Remastered",,,2001,movie,Home Plex,plex,1073741824,1.0 GB,4k,hevc,,2025-01-10T12:00:00.000Z,Never,0,101'
		);
		expect(lines[2]).toBe(
			'Half Loop,Severance,,2022,episode,Studio Jellyfin,jellyfin,2147483648,2.0 GB,,,,2025-02-01T08:30:00.000Z,2025-03-15T20:00:00.000Z,2,203'
		);
		expect(lines[3]).toBe(
			'Feather,Nujabes,Modal Soul,2005,track,Studio Jellyfin,jellyfin,20971520,20.0 MB,,,flac,2025-03-01T10:00:00.000Z,Never,0,309'
		);
		expect(lines[4]).toBe('');
	});

	it('generates clean CSV filenames for threshold days and never-played', () => {
		expect(staleMediaCsvFilename('Movies', 180)).toBe('miru-stale-movies-180d.csv');
		expect(staleMediaCsvFilename('TV Shows & Anime!', 0)).toBe('miru-stale-tv-shows-anime-never-played.csv');
		expect(staleMediaCsvFilename('   ', 90)).toBe('miru-stale-library-90d.csv');
	});
});
